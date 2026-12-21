package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore;
import com.apexbank.shared.telegram.TelegramBot;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class TelegramPollingIntegrationTest {
    @Autowired private JdbcClient jdbc;
    @Autowired private TelegramPolling polling;
    @MockitoSpyBean private TelegramLinkStore store;
    private final TelegramBot bot = mock(TelegramBot.class);

    @BeforeEach
    void resetCheckpoint() {
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = NULL, last_nonempty_at = NULL,
                    lease_owner = NULL, lease_expires_at = NULL
                """).update();
    }

    @Test
    void firstPollOmitsOffsetAndCheckpointsIgnoredUpdates() {
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(71, null, null)));
        polling.poll(bot);
        assertThat(offset()).isEqualTo(72);
        verify(bot).getUpdates(isNull(), any());
    }

    @Test
    void idlePollCanSafelyAcceptRandomizedLowerUpdateId() {
        jdbc.sql("""
                UPDATE telegram_update_checkpoint SET next_offset = 90000,
                    last_nonempty_at = statement_timestamp() - interval '7 days'
                """).update();
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(51, null, null)));
        polling.poll(bot);
        assertThat(offset()).isEqualTo(52);
        verify(bot).getUpdates(isNull(), any());
    }

    @Test
    void heldLeaseAvoidsProviderAndStolenLeaseCannotCommit() {
        var holder = UUID.randomUUID();
        store.acquire(holder).orElseThrow();
        polling.poll(bot);
        verifyNoInteractions(bot);
        store.release(holder);
        when(bot.getUpdates(isNull(), any())).thenAnswer(request -> {
            jdbc.sql("""
                    UPDATE telegram_update_checkpoint SET lease_expires_at = statement_timestamp() - interval '1 second'
                    """).update();
            store.acquire(holder).orElseThrow();
            return List.of(new TelegramBot.Update(10, null, null));
        });
        polling.poll(bot);
        assertThat(offset()).isNull();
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
        when(bot.getUpdates(eq(301L), any())).thenReturn(List.of(new TelegramBot.Update(300, null, null)));
        assertThatThrownBy(() -> polling.poll(bot)).isInstanceOf(TelegramBot.Unavailable.class);
        assertThat(offset()).isEqualTo(301);
    }

    @Test
    void failedCheckpointLeavesTheStartingOffsetAvailableForReplay() {
        when(bot.getUpdates(isNull(), any())).thenReturn(List.of(new TelegramBot.Update(41, null, null)));
        doThrow(new DataAccessResourceFailureException("synthetic write failure")).when(store).advance(any(), eq(42L));
        assertThatThrownBy(() -> polling.poll(bot)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(offset()).isNull();
        assertThat(jdbc.sql("SELECT lease_owner IS NULL FROM telegram_update_checkpoint").query(Boolean.class).single()).isTrue();
    }

    private Long offset() {
        return jdbc.sql("SELECT next_offset FROM telegram_update_checkpoint")
                .query((row, index) -> row.getObject(1, Long.class)).list().getFirst();
    }
}
