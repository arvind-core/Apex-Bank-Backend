package com.apexbank.modules.auth.application.provisioning;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.EmployeePasswordValidator;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeInvitationStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeInvitationStore.Invitation;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Counter;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.Scope;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
public class EmployeeInvitationAcceptance {
    private final EmployeeInvitationStore invitations;
    private final UserAccountRepository accounts;
    private final EmployeeRepository employees;
    private final PendingEmployeeProvisioningStore pending;
    private final EmployeeInvitationSecrets secrets;
    private final PasswordEncoder encoder;
    private final OtpRateLimiter limiter;
    private final BankConfigurationService configuration;
    private final AuditRecorder audit;
    private final EntityManager entityManager;
    private final Clock clock;
    private final Environment environment;
    private final TransactionTemplate transaction;

    EmployeeInvitationAcceptance(EmployeeInvitationStore invitations, UserAccountRepository accounts,
            EmployeeRepository employees, PendingEmployeeProvisioningStore pending, EmployeeInvitationSecrets secrets,
            PasswordEncoder encoder, OtpRateLimiter limiter, BankConfigurationService configuration,
            AuditRecorder audit, EntityManager entityManager, Clock clock, Environment environment,
            PlatformTransactionManager transactions) {
        this.invitations = invitations;
        this.accounts = accounts;
        this.employees = employees;
        this.pending = pending;
        this.secrets = secrets;
        this.encoder = encoder;
        this.limiter = limiter;
        this.configuration = configuration;
        this.audit = audit;
        this.entityManager = entityManager;
        this.clock = clock;
        this.environment = environment;
        transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void accept(UUID reference, String secret, String password, String trustedIp) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Invitation acceptance owns its transaction");
        }
        limiter.enforceEmployee(List.of(new Counter(Scope.INVITATION_ACCEPT_IP, trustedIp),
                new Counter(Scope.INVITATION_ACCEPT_REFERENCE, reference.toString())));
        EmployeePasswordValidator.requireValid(password);
        try {
            var invitation = invitations.findOpen(reference).orElseThrow(EmployeeInvitationAcceptance::invalid);
            if (!isUsable(invitation, secret, now())) {
                throw invalid();
            }
            String hash = encoder.encode(password);
            transaction.executeWithoutResult(status -> establish(invitation, secret, hash));
        } catch (DataAccessException | TransactionException failure) {
            throw new ApexBankException("EMPLOYEE_PROVISIONING_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Employee credential establishment is temporarily unavailable.");
        }
    }

    private void establish(Invitation observed, String secret, String hash) {
        var expected = observed.binding();
        var account = accounts.findByIdForUpdate(expected.accountId())
                .filter(row -> row.getStatus() == UserAccountStatus.INACTIVE && row.getRole() == expected.role())
                .orElseThrow(EmployeeInvitationAcceptance::invalid);
        var employee = employees.findLockedByUserAccountId(account.getId())
                .filter(row -> row.getId().equals(expected.employeeId()) && row.getStatus() == EmployeeStatus.INACTIVE
                        && row.getUserAccountRole() == account.getRole() && row.getEmail().equals(expected.email()))
                .orElseThrow(EmployeeInvitationAcceptance::invalid);
        var instance = pending.lockPending(employee.getId()).orElseThrow(EmployeeInvitationAcceptance::invalid);
        boolean reenrollment = instance.reenrollmentGeneration() != null;
        if (reenrollment && !AuthHttpActivation.managerReactivation(environment)) {
            throw invalid();
        }
        var invitation = invitations.lockOpen(expected.reference()).orElseThrow(EmployeeInvitationAcceptance::invalid);
        boolean manager = account.getRole() == UserRole.MANAGER;
        if (!invitation.binding().equals(expected) || !expected.pendingId().equals(instance.id())
                || expected.generation() != instance.generation() || expected.revision() != account.getAuthRevision()
                || !isUsable(invitation, secret, now())) {
            throw invalid();
        }
        var grace = manager ? configuration.getManagerDeactivationGracePeriod() : null;
        Instant now = now();
        if (!invitations.consume(expected.reference(), now) || !pending.complete(instance)) {
            throw invalid();
        }

        account.replaceEmployeePasswordHash(hash, now);
        account.activate(now);
        accounts.saveAndFlush(account);
        if (manager) {
            employee.scheduleDeactivation(now.plus(grace), now);
        } else {
            employee.activate(now);
        }
        employees.saveAndFlush(employee);
        // V11 increments the account revision on the related employee update.
        entityManager.refresh(account);
        audit.recordActorEvent(account.getId(), account.getRole().name(), null,
                reenrollment ? "MANAGER_REACTIVATED" : "EMPLOYEE_INVITATION_ACCEPTED",
                "EMPLOYEE", employee.getId().toString(), AuditState.status(EmployeeStatus.INACTIVE.name()),
                AuditState.status(employee.getStatus().name()), null);
        if (manager) {
            audit.recordSystemEvent("MANAGER_DEACTIVATION_SCHEDULED", "EMPLOYEE", employee.getId().toString());
        }
    }

    private boolean isUsable(Invitation invitation, String secret, Instant now) {
        return now.isBefore(invitation.expiresAt()) && secrets.matches(invitation.binding(), secret, invitation.digest());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("INVALID_EMPLOYEE_INVITATION", HttpStatus.BAD_REQUEST, "Invalid employee invitation.");
    }
}
