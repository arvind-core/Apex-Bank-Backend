package com.apexbank.modules.auth.application.recovery.delivery;

import java.util.function.BooleanSupplier;
import com.apexbank.shared.scheduling.Production;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import org.springframework.context.event.EventListener;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository.Claim;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.security.AuthHttpActivation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class RecoveredLoginIdDelivery {
    private static final int BATCH_SIZE = 10;
    private static final Duration LEASE = Duration.ofSeconds(45);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(10);
    private final RecoveredLoginIdDeliveryRepository intents;
    private final UserAccountRepository accounts;
    private final AuthenticationEmailResolver emails;
    private final EmailSender sender;
    private final Clock clock;
    private final Environment environment;
    private final TransactionTemplate transaction;

    RecoveredLoginIdDelivery(RecoveredLoginIdDeliveryRepository intents, UserAccountRepository accounts,
                             AuthenticationEmailResolver emails, EmailSender sender, Clock clock, Environment environment,
                             PlatformTransactionManager transactions) {
        this.intents = intents;
        this.accounts = accounts;
        this.emails = emails;
        this.sender = sender;
        this.clock = clock;
        this.environment = environment;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID challengeId, UUID ownerId, long revision, Instant now, Instant expiresAt) {
        intents.insert(challengeId, ownerId, revision, now, expiresAt);
    }

    public int processBatch() {
        return processBatch(true, AuthHttpActivation.employeeRecovery(environment));
    }

    int processBatch(boolean customer, boolean employee) {
        return processBatch(customer, employee, () -> true);
    }

    private int processBatch(boolean customer, boolean employee, BooleanSupplier canStart) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Recovery email processing requires a standalone invocation");
        }
        if (canStart.getAsBoolean()) {
            transaction.executeWithoutResult(status -> intents.retireUnconfirmed(now(), customer, employee, BATCH_SIZE));
        }
        int processed = 0;
        while (processed < BATCH_SIZE && canStart.getAsBoolean()) {
            Instant now = now();
            var claimed = transaction.execute(status -> intents.claim(now, now.plus(LEASE), customer, employee));
            if (claimed.isEmpty()) {
                break;
            }
            deliver(claimed.orElseThrow());
            processed++;
        }
        return processed;
    }

    private void deliver(Claim claim) {
        Message message = transaction.execute(status -> prepare(claim));
        // The row and account locks have been released before SMTP. Keep the
        // time between the final authority check and SMTP submission short.
        Instant retryAt = null;
        String outcome = "SUPPRESSED";
        boolean uncertain = false;
        Instant checkedAt = clock.instant();
        if (message != null && !Thread.currentThread().isInterrupted() && checkedAt.isBefore(claim.expiresAt())
                && (!claim.employee() || ((AuthHttpActivation.employeeRecovery(environment)
                || Production.job(environment, "RECOVERY_EMAIL"))
                && (message.deactivationDeadline() == null
                || checkedAt.isBefore(message.deactivationDeadline()))))) {
            try {
                sender.send(message.recipient(), "Recover your Apex Bank User ID",
                        claim.employee() ? message.loginId() : "Your Apex Bank User ID is: " + message.loginId());
                outcome = "SUBMITTED";
            } catch (EmailDeliveryException unavailable) {
                if (unavailable.acceptance() == EmailDeliveryException.Acceptance.RETRYABLE_REFUSAL) {
                    retryAt = now().plus(RETRY_DELAY);
                }
                uncertain = unavailable.acceptance() == EmailDeliveryException.Acceptance.UNKNOWN;
                outcome = uncertain ? "ACCEPTANCE_UNKNOWN" : "REFUSED";
            }
        }
        Instant now = now();
        Instant retry = retryAt;
        boolean acceptanceUncertain = uncertain;
        if (Boolean.TRUE.equals(transaction.execute(status -> intents.finish(claim, now, retry, acceptanceUncertain)))) {
            log.atInfo().addKeyValue("event", "RECOVERED_LOGIN_ID_EMAIL_PROCESSED")
                    .addKeyValue("operation", "RECOVERY_EMAIL").addKeyValue("outcome", outcome)
                    .log("Recovered login ID email intent processed");
        }
    }

    private Message prepare(Claim claim) {
        var owner = accounts.findByIdForUpdate(claim.ownerId()).orElse(null);
        if (owner == null || owner.getAuthRevision() != claim.revision()) {
            return null;
        }
        if (claim.employee()) {
            var destination = emails.resolveEmployeeRecovery(owner).orElse(null);
            Instant now = now();
            if (destination == null || !destination.isCurrentAt(now) || !intents.matchesEmployeeChallenge(claim, destination.employeeId(), owner.getRole().name(),
                            destination.email(), now) || !intents.beginSubmission(claim, now)) {
                return null;
            }
            return new Message(destination.email(), owner.getLoginId(), destination.deactivationDeadline());
        }
        if (owner.getRole() != UserRole.CUSTOMER) {
            return null;
        }
        String email = emails.resolve(owner).orElse(null);
        return email != null && intents.beginSubmission(claim, now())
                ? new Message(email, owner.getLoginId(), null) : null;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private record Message(String recipient, String loginId, Instant deactivationDeadline) {
        @Override public String toString() { return "RecoveryEmail[REDACTED]"; }
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.RECOVERY_EMAIL || !event.canStart()) {
            return;
        }
        boolean customer = MaintenanceRequested.customerRecoveryEnabled(environment);
        boolean employee = MaintenanceRequested.employeeRecoveryEnabled(environment);
        if (customer || employee) {
            processBatch(customer, employee, event::canStart);
        }
    }
}
