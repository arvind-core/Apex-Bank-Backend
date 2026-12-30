package com.apexbank.modules.statement.application;

import com.apexbank.shared.scheduling.Production;
import static com.apexbank.modules.statement.domain.StatementTiming.DELIVERY_BUDGET_MILLIS;
import static com.apexbank.modules.statement.domain.StatementTiming.MAIL_BUDGET_MILLIS;
import static com.apexbank.modules.statement.domain.StatementTiming.STORAGE_BUDGET_MILLIS;

import com.apexbank.modules.statement.application.GenerateStatement.GenerationFailure;
import com.apexbank.modules.statement.application.StatementStorage.IntegrityFailure;
import com.apexbank.modules.statement.application.StatementStorage.Unavailable;
import com.apexbank.modules.statement.domain.StatementChecksum;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.infrastructure.StatementCache;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.Lease;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.Resend;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.SendOutcome;
import com.apexbank.shared.email.AttachmentEmailSender;
import com.apexbank.shared.scheduling.StatementJobRequested;
import java.time.Clock;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
@Slf4j
public class StatementWorker {
    private static final int MAX_BATCH = 4;
    private static final int SQL_BUDGET = 6_000;
    private static final int RENDER_BUDGET = 23_000;

    private final Environment environment;
    private final StatementWorkStore work;
    private final GenerateStatement generator;
    private final StatementStorage storage;
    private final AttachmentEmailSender email;
    private final StatementCache cache;
    private final Clock clock;

    @EventListener
    public void process(StatementJobRequested event) {
        if (!Production.enabled(environment) && !environment.matchesProfiles("local & !prod", "test & !prod")) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Statement worker requires an independent invocation.");
        }
        IntSupplier remaining = event.remainingMillis();
        boolean generation = enabled("generation");
        boolean delivery = enabled("delivery");
        if ((generation || delivery || enabled("cleanup")) && remaining.getAsInt() >= SQL_BUDGET) {
            work.expireGeneration();
        }
        switch (event.kind()) {
            case GENERATION -> {
                if (generation && storage.destination().isPresent()) {
                    batch(remaining, RENDER_BUDGET, work::claimGeneration, lease -> generate(lease, remaining));
                }
            }
            case MAINTENANCE -> {
                if ((delivery || enabled("cleanup")) && remaining.getAsInt() >= SQL_BUDGET) {
                    work.expireResends();
                }
                if (delivery && email.available() && storage.destination().isPresent()) {
                    batch(remaining, DELIVERY_BUDGET_MILLIS, work::claimInitialDelivery,
                            lease -> initialDelivery(lease, remaining));
                    batch(remaining, DELIVERY_BUDGET_MILLIS, work::claimResend,
                            resend -> resend(resend, remaining));
                }
                if (enabled("cleanup")) {
                    if (storage.destination().isPresent()) {
                        batch(remaining, STORAGE_BUDGET_MILLIS, work::claimObjectCleanup, this::cleanupObject);
                    }
                    if (remaining.getAsInt() >= SQL_BUDGET) {
                        work.purgeMetadata();
                    }
                }
            }
        }
    }

    private void generate(Lease lease, IntSupplier remaining) {
        try {
            var pending = work.pendingUpload(lease);
            if (pending.isPresent()) {
                var object = pending.orElseThrow();
                if (!canStart(lease, remaining, STORAGE_BUDGET_MILLIS)) {
                    return;
                }
                if (storage.get(object).isPresent()) {
                    work.confirmUpload(lease, object.id());
                    return;
                }
                if (!work.retireUpload(lease, object.id())) {
                    return;
                }
            }
            if (!canStart(lease, remaining, RENDER_BUDGET)) {
                return;
            }
            var file = generator.generate(lease);
            if (file.isEmpty() || !canStart(lease, remaining, STORAGE_BUDGET_MILLIS)) {
                return;
            }
            byte[] bytes = file.orElseThrow().bytes();
            var intent = work.startUpload(lease, storage.destination().orElseThrow(Unavailable::new),
                    bytes.length, StatementChecksum.compute(bytes));
            if (intent.isEmpty() || !canStart(lease, remaining, STORAGE_BUDGET_MILLIS)) {
                return;
            }
            var object = intent.orElseThrow();
            storage.put(object, bytes);
            if (!canStart(lease, remaining, STORAGE_BUDGET_MILLIS)) {
                return;
            }
            if (storage.get(object).isEmpty()) {
                throw new Unavailable();
            }
            work.confirmUpload(lease, object.id());
        } catch (IntegrityFailure invalidContent) {
            work.finishGenerationFailure(lease, Failure.STATEMENT_GENERATION_FAILED, false);
        } catch (Unavailable transientStorage) {
            work.finishGenerationFailure(lease, Failure.STATEMENT_GENERATION_FAILED, true);
        } catch (GenerationFailure failure) {
            work.finishGenerationFailure(lease, failure.failure(), false);
        }
    }

    private void initialDelivery(Lease lease, IntSupplier remaining) {
        if (!canStart(lease, remaining, DELIVERY_BUDGET_MILLIS)) {
            return;
        }
        var stored = work.storedForDelivery(lease);
        if (stored.isEmpty()) {
            return;
        }
        var object = stored.orElseThrow();
        Optional<byte[]> bytes;
        try {
            bytes = storage.get(object);
        } catch (IntegrityFailure invalidContent) {
            work.finishDeliveryPreflightFailure(lease, false);
            return;
        } catch (Unavailable temporaryFailure) {
            work.finishDeliveryPreflightFailure(lease, true);
            return;
        }
        if (bytes.isEmpty()) {
            work.finishDeliveryPreflightFailure(lease, false);
            return;
        }
        if (!canStart(lease, remaining, MAIL_BUDGET_MILLIS)) {
            return;
        }
        work.startInitialSend(lease).ifPresent(destination -> {
            SendOutcome outcome = dispatch(lease, remaining, object, destination, bytes.orElseThrow());
            if (work.finishInitialSend(lease, outcome) && outcome == SendOutcome.ACCEPTED) {
                work.readyCache(lease.id()).ifPresent(cache::repair);
            }
        });
    }

    private void resend(Resend resend, IntSupplier remaining) {
        var lease = resend.lease();
        if (!canStart(lease, remaining, DELIVERY_BUDGET_MILLIS)) {
            work.finishResendPreflightFailure(lease, true);
            return;
        }
        Optional<byte[]> bytes;
        try {
            bytes = storage.get(resend.artifact());
        } catch (IntegrityFailure invalidContent) {
            work.finishResendPreflightFailure(lease, false);
            return;
        } catch (Unavailable temporaryFailure) {
            work.finishResendPreflightFailure(lease, true);
            return;
        }
        if (bytes.isEmpty()) {
            work.finishResendPreflightFailure(lease, false);
            return;
        }
        if (!canStart(lease, remaining, MAIL_BUDGET_MILLIS)) {
            work.finishResendPreflightFailure(lease, true);
            return;
        }
        work.startResendSend(lease).ifPresent(destination ->
                work.finishResend(lease, dispatch(lease, remaining, resend.artifact(), destination, bytes.orElseThrow())));
    }

    private SendOutcome dispatch(Lease lease, IntSupplier remaining, StatementObject object,
                                 StatementWorkStore.Destination destination, byte[] bytes) {
        if (!canStart(lease, remaining, MAIL_BUDGET_MILLIS)) {
            // This worker can confirm it never entered the mail client.
            return SendOutcome.RETRYABLE_REJECTION;
        }
        return SendOutcome.valueOf(email.send(destination.email(), object.filename(), object.mediaType(), bytes).name());
    }

    private void cleanupObject(StatementWorkStore.Cleanup cleanup) {
        try {
            storage.delete(cleanup.artifact());
            work.confirmObjectDeleted(cleanup);
        } catch (Unavailable retryLater) {
            // The durable cleanup lease prevents a tight retry loop.
        }
    }

    private boolean canStart(Lease lease, IntSupplier remaining, int needed) {
        return remaining.getAsInt() >= needed && clock.instant().plusMillis(needed).isBefore(lease.until());
    }

    private boolean enabled(String work) {
        return environment.getProperty("apexbank.statement." + work + "-enabled", boolean.class, false);
    }

    private static <T> void batch(IntSupplier remaining, int needed, Supplier<Optional<T>> claim, Consumer<T> operation) {
        for (int count = 0; count < MAX_BATCH && remaining.getAsInt() >= needed; count++) {
            var next = claim.get();
            if (next.isEmpty()) {
                return;
            }
            try {
                operation.accept(next.orElseThrow());
            } catch (DataAccessException | TransactionException unavailable) {
                log.warn("Statement work could not be recorded");
            }
        }
    }
}
