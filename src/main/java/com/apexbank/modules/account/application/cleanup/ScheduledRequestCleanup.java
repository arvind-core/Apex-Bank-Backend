package com.apexbank.modules.account.application.cleanup;

import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import com.apexbank.modules.account.infrastructure.persistence.RequestCleanupScheduleStore;
import com.apexbank.modules.account.infrastructure.persistence.RequestCleanupScheduleStore.Pass;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.BankPolicyValues.RequestCleanupPolicy;
import com.apexbank.modules.customer.application.profile.ProfileChangeExpiry;
import com.apexbank.shared.scheduling.RequestCleanupActivation;
import com.apexbank.shared.scheduling.RequestCleanupRequested;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.function.IntSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
public class ScheduledRequestCleanup {
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final int BATCH_SIZE = 25;
    private static final int TIMEOUT_SECONDS = 5;

    private final Clock clock;
    private final DatabaseTime databaseTime;
    private final Environment environment;
    private final BankConfigurationService configuration;
    private final RequestCleanupScheduleStore schedule;
    private final MoneyRequests moneyRequests;
    private final AccountClosures closures;
    private final BranchTransferExpiry branchTransfers;
    private final ProfileChangeExpiry profileChanges;
    private final PaymentQuotes paymentQuotes;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    ScheduledRequestCleanup(Clock clock, DatabaseTime databaseTime, Environment environment,
                            BankConfigurationService configuration, RequestCleanupScheduleStore schedule,
                            MoneyRequests moneyRequests, AccountClosures closures, BranchTransferExpiry branchTransfers,
                            ProfileChangeExpiry profileChanges, PaymentQuotes paymentQuotes, JdbcClient jdbc,
                            PlatformTransactionManager transactions) {
        this.clock = clock;
        this.databaseTime = databaseTime;
        this.environment = environment;
        this.configuration = configuration;
        this.schedule = schedule;
        this.moneyRequests = moneyRequests;
        this.closures = closures;
        this.branchTransfers = branchTransfers;
        this.profileChanges = profileChanges;
        this.paymentQuotes = paymentQuotes;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(TIMEOUT_SECONDS);
    }

    @EventListener
    public void process(RequestCleanupRequested event) {
        runDueBatch(event.remainingMillis());
    }

    /** Runs at most one batch. An empty result means this tick processed no batch. */
    public Optional<Result> runDueBatch(IntSupplier remainingMillis) {
        if (!RequestCleanupActivation.enabled(environment)) {
            return Optional.empty();
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Request cleanup requires a standalone invocation");
        }
        if (remainingMillis.getAsInt() < RequestCleanupRequested.MIN_REMAINING_MILLIS) {
            return Optional.empty();
        }
        var result = transaction.execute(status -> runLockedBatch(remainingMillis));
        result.ifPresent(batch -> log.info("Request cleanup committed moneyRequests={} accountClosures={} branchTransfers={} profileChanges={} paymentQuotes={}",
                batch.moneyRequests(), batch.accountClosures(), batch.branchTransfers(), batch.profileChanges(), batch.paymentQuotes()));
        return result;
    }

    private Optional<Result> runLockedBatch(IntSupplier remainingMillis) {
        jdbc.sql("SET LOCAL statement_timeout = " + TIMEOUT_SECONDS * 1_000).update();
        var locked = schedule.tryLock();
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        var policy = configuration.findRequestCleanupPolicy();
        if (policy.isEmpty() || !RequestCleanupActivation.enabled(environment)
                || remainingMillis.getAsInt() < RequestCleanupRequested.MIN_REMAINING_MILLIS) {
            return Optional.empty();
        }

        var progress = locked.get();
        var pass = progress.activePass();
        if (pass == null) {
            Instant applicationCutoff = clock.instant().truncatedTo(ChronoUnit.MICROS);
            LocalDate slot = dueSlot(progress.lastCompletedSlot(), policy.get(), applicationCutoff);
            if (slot == null) {
                return Optional.empty();
            }
            pass = new Pass(slot, databaseTime.now().truncatedTo(ChronoUnit.MICROS), applicationCutoff);
        }

        var result = new Result(moneyRequests.removeExpiredBatch(pass.databaseCutoff(), BATCH_SIZE),
                closures.removeExpiredBatch(pass.databaseCutoff(), BATCH_SIZE),
                branchTransfers.removeExpiredBatch(pass.applicationCutoff(), BATCH_SIZE),
                profileChanges.removeExpiredBatch(pass.applicationCutoff(), BATCH_SIZE),
                paymentQuotes.removeExpiredBatch(pass.databaseCutoff(), BATCH_SIZE));
        if (!result.filledBatch()) {
            schedule.complete(pass.slot());
        } else if (progress.activePass() == null) {
            schedule.keepActive(pass);
        }
        return Optional.of(result);
    }

    private static LocalDate dueSlot(LocalDate lastCompletedSlot, RequestCleanupPolicy policy, Instant now) {
        var local = now.atZone(INDIA);
        var today = local.toLocalDate();
        boolean todayReached = local.getHour() >= policy.hourIst();
        if (lastCompletedSlot == null) {
            return todayReached ? today : null;
        }
        var latestReached = todayReached ? today : today.minusDays(1);
        long days = ChronoUnit.DAYS.between(lastCompletedSlot, latestReached);
        int interval = policy.intervalDays();
        return days < interval ? null : lastCompletedSlot.plusDays(days / interval * interval);
    }

    public record Result(int moneyRequests, int accountClosures, int branchTransfers, int profileChanges, int paymentQuotes) {
        private boolean filledBatch() {
            return moneyRequests == BATCH_SIZE || accountClosures == BATCH_SIZE
                    || branchTransfers == BATCH_SIZE || profileChanges == BATCH_SIZE || paymentQuotes == BATCH_SIZE;
        }
    }
}
