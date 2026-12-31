package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.customer.application.photo.ProfilePhotoCleanup;
import com.apexbank.modules.customer.application.photo.ProfilePhotoLifecycle;
import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.insertAccount;
import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.insertCustomer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ProfilePhotoLifecycleIntegrationTest {
    private static final String DESTINATION = "a".repeat(64);
    private static final AtomicInteger PHONES = new AtomicInteger(100);
    private final Map<UUID, byte[]> objects = new ConcurrentHashMap<>();

    @Autowired ProfilePhotoLifecycle lifecycle;
    @Autowired ProfilePhotoCleanup cleanup;
    @Autowired ProfilePhotoStore photos;
    @Autowired JdbcClient jdbc;
    @MockitoBean ProfilePhotoStorage storage;
    @MockitoSpyBean(name = "transactionManager") PlatformTransactionManager manager;

    @BeforeEach
    void providers() {
        jdbc.sql("""
                UPDATE customer SET profile_photo_object_key = NULL, profile_photo_revision = NULL,
                    profile_photo_size = NULL, profile_photo_type = NULL, profile_photo_updated_at = NULL
                WHERE profile_photo_revision IS NOT NULL
                """).update();
        jdbc.sql("DELETE FROM profile_photo_object").update();
        jdbc.sql("DELETE FROM profile_photo_storage").update();
        when(storage.destinationFingerprint()).thenReturn(Optional.of(DESTINATION));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            UUID id = invocation.getArgument(0);
            assertThat(objects.putIfAbsent(id, invocation.getArgument(1))).isNull();
            return null;
        }).when(storage).put(any(UUID.class), any(byte[].class));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            UUID revision = invocation.getArgument(0);
            assertThat(jdbc.sql("SELECT count(*) FROM customer WHERE profile_photo_revision = :revision")
                    .param("revision", revision).query(Integer.class).single()).isZero();
            objects.remove(revision);
            return null;
        }).when(storage).delete(any(UUID.class));
    }

    @Test
    void createsReplacesReplaysAndRemovesWithoutDeletingALaterVersion() throws Exception {
        Actor owner = actor();
        byte[] blue = png(Color.BLUE);
        byte[] green = png(Color.GREEN);
        String firstKey = key();
        var created = write(owner, true, firstKey, blue);
        assertThat(created.active()).isTrue();
        assertThat(write(owner, true, firstKey, blue)).isEqualTo(created);
        assertStatus(() -> write(owner, true, firstKey, green), HttpStatus.CONFLICT);
        assertStatus(() -> write(owner, true, key(), green), HttpStatus.CONFLICT);
        var replaced = write(owner, false, key(), green);
        assertThat(replaced.revision()).isNotEqualTo(created.revision());
        assertThat(write(owner, true, firstKey, blue)).isEqualTo(new ProfilePhotoLifecycle.Result(
                created.revision(), created.updatedAt(), false));
        assertThat(cleanup.removeInactiveBatch()).isGreaterThanOrEqualTo(1);
        assertThat(objects).containsOnlyKeys(replaced.revision());

        String deleteKey = key();
        lifecycle.remove(owner, deleteKey);
        assertThat(photos.findByOwner(owner.userId()).orElseThrow().hasKey()).isFalse();
        assertStatus(() -> write(owner, false, key(), blue), HttpStatus.NOT_FOUND);
        var later = write(owner, true, key(), blue);
        lifecycle.remove(owner, deleteKey);
        assertThat(current(owner)).isEqualTo(later.revision());
        cleanup.removeInactiveBatch();
        assertThat(objects).containsOnlyKeys(later.revision());
        assertThat(jdbc.sql("""
                SELECT email, nickname, phone_number, full_name FROM customer WHERE user_account_id = :owner
                """).param("owner", owner.userId()).query().singleRow())
                .containsEntry("email", owner.email()).containsEntry("phone_number", owner.phone())
                .containsEntry("full_name", "Test Customer").containsEntry("nickname", "Profile Fixture");
        assertThat(jdbc.sql("""
                SELECT action FROM audit_log WHERE user_account_id = :owner ORDER BY created_at, id
                """).param("owner", owner.userId()).query(String.class).list())
                .containsExactlyInAnyOrder("CUSTOMER_PROFILE_PHOTO_CREATED", "CUSTOMER_PROFILE_PHOTO_REPLACED",
                        "CUSTOMER_PROFILE_PHOTO_REMOVED", "CUSTOMER_PROFILE_PHOTO_CREATED");
    }

    @Test
    void failedUploadAndFailedAuditPreserveTheActivePhotoAndFailedDeleteIsRetried() throws Exception {
        Actor owner = actor();
        byte[] blue = png(Color.BLUE);
        byte[] green = png(Color.GREEN);
        var original = write(owner, true, key(), blue);
        doThrow(new ProfilePhotoStorage.Unavailable()).when(storage).put(any(UUID.class), any(byte[].class));
        assertStatus(() -> write(owner, false, key(), green), HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(current(owner)).isEqualTo(original.revision());
        doAnswer(invocation -> {
            objects.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(storage).put(any(UUID.class), any(byte[].class));
        String replacement = key();
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT reject_photo_replacement_test
                CHECK (user_account_id <> '%s'::uuid OR action <> 'CUSTOMER_PROFILE_PHOTO_REPLACED')
                """.formatted(owner.userId())).update();
        try {
            assertStatus(() -> write(owner, false, replacement, green), HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(current(owner)).isEqualTo(original.revision());
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT reject_photo_replacement_test").update();
        }
        var current = write(owner, false, replacement, green);
        doThrow(new ProfilePhotoStorage.Unavailable()).when(storage).delete(eq(original.revision()));
        cleanup.removeInactiveBatch();
        assertThat(current(owner)).isEqualTo(current.revision());
        assertThat(objects).containsKey(original.revision());
        doAnswer(invocation -> {
            objects.remove(original.revision());
            return null;
        }).when(storage).delete(eq(original.revision()));
        due(original.revision());
        cleanup.removeInactiveBatch();
        assertThat(objects).doesNotContainKey(original.revision());
        assertThat(objects).containsKey(current.revision());
    }

    @Test
    void recoversACommitWhoseResponseWasLostWithoutRetiringTheWinner() throws Exception {
        Actor owner = actor();
        byte[] blue = png(Color.BLUE);
        var lost = new AtomicInteger();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            lost.incrementAndGet();
            throw new TransactionSystemException("Synthetic lost commit response");
        }).when(manager).commit(argThat(status -> status instanceof DefaultTransactionStatus transaction
                && ("com.apexbank.modules.customer.application.photo.ProfilePhotoTransactions.complete"
                        .equals(transaction.getTransactionName())
                    || "com.apexbank.modules.customer.application.photo.ProfilePhotoTransactions.remove"
                        .equals(transaction.getTransactionName()))));
        var result = write(owner, true, key(), blue);
        assertThat(lost.get()).isEqualTo(1);
        assertThat(result.active()).isTrue();
        assertThat(current(owner)).isEqualTo(result.revision());
        cleanup.removeInactiveBatch();
        assertThat(objects).containsOnlyKeys(result.revision());
        lifecycle.remove(owner, key());
        assertThat(lost.get()).isEqualTo(2);
        assertThat(photos.findByOwner(owner.userId()).orElseThrow().hasKey()).isFalse();
    }

    @Test
    void serializesCompetingCreatesAndRejectsOlderReplacementAfterDeleteAndCreate() throws Exception {
        Actor owner = actor();
        byte[] blue = png(Color.BLUE);
        byte[] green = png(Color.GREEN);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var paused = new AtomicInteger();
        pauseFirstPut(entered, release, paused);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var older = workers.submit(() -> write(owner, true, key(), blue));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var winner = write(owner, true, key(), green);
                release.countDown();
                assertThatThrownBy(() -> older.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOfSatisfying(ApexBankException.class,
                                error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT));
                assertThat(current(owner)).isEqualTo(winner.revision());
            } finally {
                release.countDown();
            }
        }

        var replacing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        pauseFirstPut(replacing, resume, new AtomicInteger());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var older = workers.submit(() -> write(owner, false, key(), green));
            try {
                assertThat(replacing.await(10, TimeUnit.SECONDS)).isTrue();
                lifecycle.remove(owner, key());
                var latest = write(owner, true, key(), blue);
                resume.countDown();
                assertThatThrownBy(() -> older.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOfSatisfying(ApexBankException.class,
                                error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT));
                assertThat(current(owner)).isEqualTo(latest.revision());
            } finally {
                resume.countDown();
            }
        }
    }

    @Test
    void abandonedClaimSurvivesACrashAndAnotherBucketCannotClaimIt() {
        UUID candidate = UUID.randomUUID();
        assertThat(photos.reserve(candidate, "b".repeat(64), DESTINATION)).isTrue();
        objects.put(candidate, new byte[]{1});
        due(candidate);
        var claim = photos.claim(DESTINATION, UUID.randomUUID()).orElseThrow();
        assertThat(claim.revision()).isEqualTo(candidate);
        assertThat(photos.activate(candidate)).isFalse();
        assertThat(photos.claim(DESTINATION, UUID.randomUUID())).isEmpty();
        due(candidate);
        when(storage.destinationFingerprint()).thenReturn(Optional.of("c".repeat(64)));
        assertThat(cleanup.removeInactiveBatch()).isZero();
        assertThat(objects).containsKey(candidate);
        assertThat(photos.reserve(UUID.randomUUID(), "b".repeat(64), "c".repeat(64))).isFalse();
        when(storage.destinationFingerprint()).thenReturn(Optional.of(DESTINATION));
        WakeFixture.dispatchDue(manager, jdbc, java.time.Clock.systemUTC(), "PROFILE_PHOTO_CLEANUP",
                () -> assertThat(cleanup.removeInactiveBatch()).isEqualTo(1));
        assertThat(objects).isEmpty();
    }

    @Test
    void disabledStorageDoesNotBlockLegacyReferenceRemovalOrInactiveOwnerChecks() throws Exception {
        Actor owner = actor();
        String legacy = "legacy/test-only";
        jdbc.sql("UPDATE customer SET profile_photo_object_key = :legacy WHERE user_account_id = :owner")
                .param("legacy", legacy).param("owner", owner.userId()).update();
        when(storage.destinationFingerprint()).thenReturn(Optional.empty());
        lifecycle.remove(owner, key());
        assertThat(photos.findByOwner(owner.userId()).orElseThrow().hasKey()).isFalse();
        assertStatus(() -> write(owner, true, key(), png(Color.BLUE)), HttpStatus.SERVICE_UNAVAILABLE);
        verify(storage, never()).delete(any());
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :owner").param("owner", owner.userId()).update();
        assertStatus(() -> lifecycle.remove(owner, key()), HttpStatus.UNAUTHORIZED);
    }

    private void pauseFirstPut(CountDownLatch entered, CountDownLatch release, AtomicInteger invocations) {
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            objects.put(invocation.getArgument(0), invocation.getArgument(1));
            if (invocations.getAndIncrement() == 0) {
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(storage).put(any(UUID.class), any(byte[].class));
    }

    private ProfilePhotoLifecycle.Result write(Actor owner, boolean create, String key, byte[] bytes) {
        return lifecycle.upload(owner, create, key, new ByteArrayInputStream(bytes), "image/png");
    }

    private void due(UUID revision) {
        jdbc.sql("UPDATE profile_photo_object SET due_at = now() - interval '1 second' WHERE revision = :revision")
                .param("revision", revision).update();
    }

    private UUID current(Actor owner) {
        return photos.findByOwner(owner.userId()).orElseThrow().photo().revision();
    }

    private Actor actor() {
        UUID owner = insertAccount(jdbc, "CUSTOMER");
        String email = owner + "@example.test";
        String phone = String.valueOf(9_600_000_000L + PHONES.incrementAndGet());
        insertCustomer(jdbc, owner, email, phone, null);
        jdbc.sql("UPDATE customer SET nickname = 'Profile Fixture' WHERE user_account_id = :owner")
                .param("owner", owner).update();
        return new Actor(owner, email, phone);
    }

    private static byte[] png(Color color) throws Exception {
        var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color.getRGB());
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "PNG", output);
        return output.toByteArray();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApexBankException.class,
                error -> assertThat(error.getStatus()).isEqualTo(status));
    }

    private record Actor(UUID userId, String email, String phone) implements AuthenticatedIdentity {
        @Override public String role() { return "CUSTOMER"; }
        @Override public String getName() { return userId.toString(); }
    }
}
