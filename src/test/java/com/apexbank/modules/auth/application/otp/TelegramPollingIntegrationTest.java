package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Checkpoint;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.shared.telegram.TelegramBot;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TelegramPollingIntegrationTest.RedisFixture.class})
class TelegramPollingIntegrationTest {
    @Autowired private JdbcClient jdbc;
    @Autowired private TelegramPolling polling;
    @Autowired private RedisStringStore redis;
    @MockitoSpyBean private TelegramPollingCache cache;
    @MockitoSpyBean private TelegramLinkStore store;
    private final TelegramBot bot = mock(TelegramBot.class);

    @BeforeEach
    void resetCheckpoint() {
        redis.delete(TelegramPollingCache.CHECKPOINT_KEY);
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = NULL, last_nonempty_at = NULL,
                    lease_owner = NULL, lease_expires_at = NULL
                """).update();
    }

    @Test
    void firstPollOmitsOffsetAndCheckpointsIgnoredUpdates() {
        var match = startChallenge();
        when(bot.getUpdates(isNull(), any())).thenAnswer(request -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(new TelegramBot.Update(70, match.token(), 101L), new TelegramBot.Update(71, null, null));
        });
        doAnswer(write -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(offset()).isEqualTo(72);
            assertThat(state(match.id())).isEqualTo("MATCHED");
            return write.callRealMethod();
        }).when(cache).refresh(any(), anyList());
        polling.poll(bot);
        assertThat(offset()).isEqualTo(72);
        verify(bot).getUpdates(isNull(), any());
        awaitCache(72, match.id());
        verify(cache).refresh(any(), argThat(matches -> matches.size() == 1));
    }

    @Test
    void idlePollCanSafelyAcceptRandomizedLowerUpdateId() {
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = 90000,
                    last_nonempty_at = statement_timestamp() - interval '7 days'
                """).update();
        redis.set(TelegramPollingCache.CHECKPOINT_KEY, "00000000000000000000:90000", Duration.ofMinutes(1));
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(51, null, null)));
        polling.poll(bot);
        assertThat(offset()).isEqualTo(52);
        awaitCache(52);
        cache.writeCommitted(new Checkpoint(90000, Instant.now().minus(Duration.ofDays(7))), List.of());
        assertThat(redis.get(TelegramPollingCache.CHECKPOINT_KEY).orElseThrow()).endsWith(":52");
        verify(bot).getUpdates(isNull(), any());
    }

    @Test
    void heldLeaseAvoidsProviderAndStolenLeaseCannotCommit() {
        var holder = UUID.randomUUID();
        store.acquire(holder).orElseThrow();
        polling.poll(bot);
        verifyNoInteractions(bot);
        store.release(holder);
        var match = startChallenge();
        when(bot.getUpdates(isNull(), any())).thenAnswer(request -> {
            jdbc.sql("""
                    UPDATE telegram_update_checkpoint SET lease_expires_at = statement_timestamp() - interval '1 second'
                    """).update();
            store.acquire(holder).orElseThrow();
            return List.of(new TelegramBot.Update(10, match.token(), 102L));
        });
        polling.poll(bot);
        assertThat(offset()).isNull();
        assertThat(state(match.id())).isEqualTo("PENDING");
        verifyNoInteractions(cache);
        assertThat(jdbc.sql("SELECT lease_owner FROM telegram_update_checkpoint").query(UUID.class).single())
                .isEqualTo(holder);
    }

    @Test
    void boundsBacklogAndDoesNotCheckpointMalformedBatch() {
        when(bot.getUpdates(any(), any())).thenAnswer(request -> {
            Long from = request.getArgument(0);
            long start = from == null ? 1 : from;
            return IntStream.range(0, 100).mapToObj(i -> new TelegramBot.Update(start + i, null, null)).toList();
        });
        polling.poll(bot);
        verify(bot, times(3)).getUpdates(any(), any());
        assertThat(offset()).isEqualTo(301);
        awaitCache(301);
        when(bot.getUpdates(eq(301L), any())).thenReturn(List.of(new TelegramBot.Update(300, null, null)));
        assertThatThrownBy(() -> polling.poll(bot)).isInstanceOf(TelegramBot.Unavailable.class);
        assertThat(offset()).isEqualTo(301);
    }

    @Test
    void failedCheckpointLeavesTheStartingOffsetAvailableForReplay() {
        var match = startChallenge();
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(41, match.token(), 103L)));
        doThrow(new DataAccessResourceFailureException("synthetic write failure")).when(store).advance(any(), eq(42L));
        assertThatThrownBy(() -> polling.poll(bot)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(offset()).isNull();
        assertThat(jdbc.sql("SELECT lease_owner IS NULL FROM telegram_update_checkpoint").query(Boolean.class).single()).isTrue();
        assertThat(state(match.id())).isEqualTo("PENDING");
        verifyNoInteractions(cache);
        doCallRealMethod().when(store).advance(any(), eq(42L));
        polling.poll(bot);
        assertThat(state(match.id())).isEqualTo("MATCHED");
        awaitCache(42, match.id());
        verify(bot, times(2)).getUpdates(isNull(), any());
    }

    @Test
    void repairsTheCheckpointAndBothFirstMatchesAfterRedisOutage() throws Exception {
        var first = startChallenge();
        var second = startChallenge();
        var unavailable = new CountDownLatch(1);
        doAnswer(write -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            unavailable.countDown();
            throw new DataAccessResourceFailureException("synthetic cache outage");
        }).when(cache).writeCommitted(any(), anyList());
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(
                new TelegramBot.Update(200, first.token(), 104L),
                new TelegramBot.Update(201, first.token(), 105L),
                new TelegramBot.Update(202, second.token(), 106L)));
        polling.poll(bot);
        assertThat(unavailable.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(offset()).isEqualTo(203);
        assertThat(redis.get(TelegramPollingCache.CHECKPOINT_KEY)).isEmpty();
        assertThat(redis.get(TelegramPollingCache.matchKey(first.id()))).isEmpty();
        assertThat(firstMatchWasRetained(first.id())).isTrue();
        assertThat(state(second.id())).isEqualTo("MATCHED");

        doCallRealMethod().when(cache).writeCommitted(any(), anyList());
        redis.set(TelegramPollingCache.CHECKPOINT_KEY, "stale", Duration.ofMinutes(1));
        redis.set(TelegramPollingCache.matchKey(first.id()), "stale", Duration.ofMinutes(1));
        when(bot.getUpdates(eq(203L), any())).thenReturn(List.of());
        polling.poll(bot);
        awaitCache(203, first.id(), second.id());
        verify(bot).getUpdates(eq(203L), any());
        assertThat(firstMatchWasRetained(first.id())).isTrue();
    }

    private boolean firstMatchWasRetained(UUID id) {
        return jdbc.sql("SELECT matched_telegram_chat_id = 104 FROM telegram_link_challenge WHERE id = :id")
                .param("id", id).query(Boolean.class).single();
    }

    private void awaitCache(long offset, UUID... ids) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(redis.get(TelegramPollingCache.CHECKPOINT_KEY).orElse("")).endsWith(":" + offset);
            for (UUID id : ids) {
                assertThat(redis.get(TelegramPollingCache.matchKey(id))).contains("MATCHED");
            }
        });
    }

    private Start startChallenge() {
        UUID id = UUID.randomUUID();
        String token = TelegramLinkTokens.generate();
        jdbc.sql("""
                WITH actor AS (
                    INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES (:id, :login, 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now()) RETURNING id
                )
                INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number, address_line1,
                    city, state, postal_code, country, created_at, updated_at)
                SELECT :id, id, 'Synthetic Customer', DATE '1990-01-01', :email, :phone, 'Fixture road',
                    'Pune', 'Maharashtra', '411001', 'IN', now(), now() FROM actor
                """).param("id", id).param("login", "telegram-fixture-" + id).param("email", id + "@example.test")
                .param("phone", "9000000" + PHONES.incrementAndGet()).update();
        UUID revision = jdbc.sql("SELECT notification_telegram_revision FROM customer WHERE id = :id")
                .param("id", id).query(UUID.class).single();
        store.create(id, id, UUID.randomUUID(), 1, revision, TelegramLinkTokens.hash(token), null);
        return new Start(id, token);
    }

    private String state(UUID id) {
        return jdbc.sql("SELECT status FROM telegram_link_challenge WHERE id = :id")
                .param("id", id).query(String.class).single();
    }

    private static final java.util.concurrent.atomic.AtomicInteger PHONES = new java.util.concurrent.atomic.AtomicInteger(100);

    private record Start(UUID id, String token) {
        @Override public String toString() { return "SyntheticTelegramStart[REDACTED]"; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedisFixture {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> telegramRedis() {
            return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        }
    }

    private Long offset() {
        return jdbc.sql("SELECT next_offset FROM telegram_update_checkpoint")
                .query((row, index) -> row.getObject(1, Long.class)).list().getFirst();
    }
}
