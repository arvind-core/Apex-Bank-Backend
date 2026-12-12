package com.apexbank.modules.auth.application.provisioning;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.IdentityUniqueConstraint;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Operation;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Target;
import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordHash;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeInvitationStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore.Pending;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets;
import com.apexbank.modules.auth.infrastructure.security.invitation.EmployeeInvitationSecrets.Binding;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.shared.email.EmailAddressValidator;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
public class EmployeeProvisioning {
    private static final Duration RETENTION = Duration.ofHours(24);
    private final ProvisioningStepUpOperations stepUp;
    private final UserAccountRepository accounts;
    private final EmployeeRepository employees;
    private final PendingEmployeeProvisioningStore pending;
    private final EmployeeInvitationStore invitations;
    private final EmployeeInvitationSecrets secrets;
    private final PasswordEncoder passwordEncoder;
    private final EntityManager entityManager;
    private final AuditRecorder audit;
    private final EmailSender email;
    private final Clock clock;
    private final TransactionTemplate transaction;

    EmployeeProvisioning(ProvisioningStepUpOperations stepUp, UserAccountRepository accounts,
            EmployeeRepository employees, PendingEmployeeProvisioningStore pending, EmployeeInvitationStore invitations,
            EmployeeInvitationSecrets secrets, PasswordEncoder passwordEncoder, EntityManager entityManager,
            AuditRecorder audit, EmailSender email, Clock clock, PlatformTransactionManager transactions) {
        this.stepUp = stepUp;
        this.accounts = accounts;
        this.employees = employees;
        this.pending = pending;
        this.invitations = invitations;
        this.secrets = secrets;
        this.passwordEncoder = passwordEncoder;
        this.entityManager = entityManager;
        this.audit = audit;
        this.email = email;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Created create(AuthenticatedIdentity actor, Target target, String key, UUID proof, String trustedIp) {
        if (target.operation().creationRole() == null) {
            throw new IllegalArgumentException("An employee creation target is required");
        }
        admit(actor, key, trustedIp);
        var delivery = new AtomicReference<Delivery>();
        Created created;
        try {
            String placeholderHash = proof == null ? null : passwordEncoder.encode(secrets.unguessablePlaceholder());
            if (proof != null && !AuthenticationPasswordHash.supports(placeholderHash)) {
                throw unavailable();
            }
            created = transaction.execute(status -> {
                var result = stepUp.executeAuthorized(actor, target, key, proof, RETENTION,
                        authorizedTarget -> createPending(actor, authorizedTarget, placeholderHash, delivery));
                return employees.findById(result.resultReference()).map(EmployeeProvisioning::result)
                        .orElseThrow(EmployeeProvisioning::unavailable);
            });
        } catch (DataAccessException | TransactionException failure) {
            throw IdentityUniqueConstraint.violatedBy(failure)
                    .filter(name -> "uk_user_account_login_id".equals(name) || "uk_employee_employee_number".equals(name)
                            || "uk_employee_email_lower".equals(name))
                    .map(name -> new ApexBankException("EMPLOYEE_IDENTITY_CONFLICT", HttpStatus.CONFLICT,
                            "The employee login ID, employee number or email is already in use."))
                    .orElseGet(EmployeeProvisioning::unavailable);
        }
        Delivery invitation = delivery.get();
        if (invitation != null) {
            deliver(invitation);
        }
        return created;
    }

    public void reissue(AuthenticatedIdentity actor, Target target, String key, UUID proof, String trustedIp) {
        if (target.operation() != Operation.REISSUE_INVITATION) {
            throw new IllegalArgumentException("An invitation reissue target is required");
        }
        admit(actor, key, trustedIp);
        var delivery = new AtomicReference<Delivery>();
        try {
            transaction.executeWithoutResult(status -> stepUp.executeAuthorized(actor, target, key, proof, RETENTION,
                    authorizedTarget -> replaceInvitation(actor, authorizedTarget.employeeId(), delivery)));
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
        if (delivery.get() != null) {
            deliver(delivery.get());
        }
    }

    private void admit(AuthenticatedIdentity actor, String key, String trustedIp) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Employee provisioning owns its transaction");
        }
        IdempotencyService.digestKey(key);
        stepUp.admitSubmission(actor, trustedIp);
    }

    private UUID replaceInvitation(AuthenticatedIdentity actor, UUID employeeId, AtomicReference<Delivery> delivery) {
        // The authorization boundary holds the target account, employee and pending locks.
        Pending current = pending.lockPending(employeeId).orElseThrow(EmployeeProvisioning::unavailable);
        if (!EmailAddressValidator.isValid(current.email())) {
            throw unavailable();
        }
        var account = accounts.findById(current.accountId()).orElseThrow(EmployeeProvisioning::unavailable);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        long generation = pending.advance(current);
        invitations.revokeOpen(employeeId, now);
        var binding = new Binding(UUID.randomUUID(), current.id(), employeeId, current.accountId(),
                current.role(), current.email(), current.revision(), generation);
        delivery.set(issue(binding, account.getLoginId(), now));
        audit.recordActorEvent(actor.userId(), UserRole.ADMIN.name(), null, "EMPLOYEE_INVITATION_REISSUED",
                "EMPLOYEE", employeeId.toString());
        return employeeId;
    }

    private UUID createPending(AuthenticatedIdentity actor, Target target, String placeholderHash,
                               AtomicReference<Delivery> delivery) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UserRole role = target.operation().creationRole();
        UserAccount account = UserAccount.create(target.loginId(), placeholderHash, role, now);
        account.deactivate(now);
        accounts.saveAndFlush(account);
        Employee employee = Employee.create(account, target.employeeNumber(), target.fullName(), target.email(), now);
        employee.deactivate(now);
        employees.saveAndFlush(employee);
        // V11 advances the account revision when the employee association is inserted.
        entityManager.refresh(account);

        UUID pendingId = pending.create(employee.getId());
        var binding = new Binding(UUID.randomUUID(), pendingId, employee.getId(), account.getId(), role,
                employee.getEmail(), account.getAuthRevision(), 1);
        delivery.set(issue(binding, account.getLoginId(), now));
        audit.recordActorEvent(actor.userId(), UserRole.ADMIN.name(), null,
                role == UserRole.MANAGER ? "MANAGER_CREATED" : "ADMIN_CREATED",
                "EMPLOYEE", employee.getId().toString(), null, AuditState.status("INACTIVE"), null);
        return employee.getId();
    }

    private Delivery issue(Binding binding, String loginId, Instant now) {
        var issued = secrets.issue(binding);
        Instant expiresAt = now.plus(secrets.validity());
        invitations.insert(binding, issued.digest(), now, expiresAt);
        return new Delivery(binding.email(), loginId, binding.reference(), issued.secret(), expiresAt);
    }

    private void deliver(Delivery invitation) {
        try {
            email.send(invitation.email(), "Apex Bank employee invitation", """
                    An administrator created your Apex Bank employee identity.

                    Login ID: %s
                    Invitation reference: %s
                    Setup credential: %s
                    Expires at: %s

                    Keep the setup credential private.
                    """.formatted(invitation.loginId(), invitation.reference(), invitation.secret(), invitation.expiresAt()));
        } catch (RuntimeException failure) {
            log.warn("Employee invitation submission could not be confirmed after provisioning committed");
        }
    }

    private static Created result(Employee employee) {
        return new Created(employee.getId(), employee.getUserAccount().getId(),
                employee.getUserAccountRole(), "PENDING_CREDENTIALS");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("EMPLOYEE_PROVISIONING_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Employee provisioning is temporarily unavailable.");
    }

    private record Delivery(String email, String loginId, UUID reference, String secret, Instant expiresAt) {
        @Override public String toString() { return "EmployeeInvitationDelivery[REDACTED]"; }
    }

    public record Created(UUID employeeId, UUID userId, UserRole role, String status) { }
}
