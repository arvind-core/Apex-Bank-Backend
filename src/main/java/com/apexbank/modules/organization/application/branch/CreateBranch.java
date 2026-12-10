package com.apexbank.modules.organization.application.branch;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.finance.application.central.AllocateInitialBranchFunds;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.domain.branch.BranchManagerAssignment;
import com.apexbank.modules.organization.infrastructure.persistence.BranchCreationStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@EnableConfigurationProperties(BranchCreationProperties.class)
public class CreateBranch {
    private static final String OPERATION = "BRANCH_CREATION";

    private final CurrentIdentityService identities;
    private final ManagerIdentityService managers;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final BranchCreationStore branches;
    private final AllocateInitialBranchFunds funding;
    private final AuditRecorder audit;
    private final Clock clock;
    private final BranchCreationProperties properties;
    private final TransactionTemplate transaction;

    CreateBranch(CurrentIdentityService identities, ManagerIdentityService managers,
                 BankConfigurationService configuration, IdempotencyService idempotency, BranchCreationStore branches,
                 AllocateInitialBranchFunds funding, AuditRecorder audit, Clock clock,
                 BranchCreationProperties properties, PlatformTransactionManager transactions) {
        this.identities = identities;
        this.managers = managers;
        this.configuration = configuration;
        this.idempotency = idempotency;
        this.branches = branches;
        this.funding = funding;
        this.audit = audit;
        this.clock = clock;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public CreatedBranch create(AuthenticatedIdentity identity, String key, String code,
                                String name, String address, UUID managerId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Branch creation owns the transaction boundary");
        }
        Branch.Details details = validateDetails(code, name, address, managerId);
        var fingerprint = RequestFingerprint.builder(OPERATION)
                .text("branchCode", details.branchCode()).text("name", details.name())
                .text("address", details.address()).uuid("managerId", managerId).build();
        try {
            return transaction.execute(status -> {
                UUID actor = identities.lockEligibleAdmin(identity);
                var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor, OPERATION), key,
                        fingerprint, retention(), () -> createAndFund(actor, details, managerId));
                return branches.findCreatedBranch(result.resultReference()).orElseThrow(CreateBranch::unavailable);
            });
        } catch (TransientDataAccessException | DataAccessResourceFailureException | CannotCreateTransactionException e) {
            throw unavailable();
        } catch (RuntimeException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation
                        && "branch_branch_code_key".equals(violation.getConstraintName())) {
                    throw new ApexBankException("BRANCH_CODE_CONFLICT", HttpStatus.CONFLICT,
                            "The branch code is already in use.");
                }
            }
            throw e;
        }
    }

    private UUID createAndFund(UUID actor, Branch.Details details, UUID managerId) {
        var amount = configuration.getInitialBranchFunding();
        var manager = managers.lockAssignmentEligibleManager(managerId).orElseThrow(CreateBranch::ineligibleManager);
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var branch = Branch.open(details, managerId, now);
        UUID branchId = branches.insertBranch(branch);
        UUID assignmentId = branches.insertAssignment(BranchManagerAssignment.start(branchId, managerId, now));
        var allocation = funding.allocate(branchId, branch.getName(), amount, now);
        managers.cancelDeactivationForAssignment(managerId).orElseThrow(CreateBranch::ineligibleManager);
        if (manager.deactivationScheduleId() != null) {
            audit.recordActorEvent(actor, "ADMIN", branchId, "MANAGER_DEACTIVATION_CANCELLED", "EMPLOYEE",
                    managerId.toString(), AuditState.managerDeactivationSchedule(manager.deactivationScheduleId(),
                            manager.deactivationDeadline()), AuditState.status("ACTIVE"), "Manager assigned to a new branch.");
        }
        branches.saveFundingSnapshot(branch, assignmentId, allocation.eventId());
        audit.recordActorEvent(actor, "ADMIN", branchId, OPERATION, "BRANCH", branchId.toString(),
                null, AuditState.branchCreated(managerId, assignmentId, allocation.transactionReference(),
                        amount, allocation.centralBalance()), null);
        return allocation.eventId();
    }

    private Duration retention() {
        Duration value = properties.branchCreationRetention();
        if (value == null || value.compareTo(Duration.of(1, ChronoUnit.MICROS)) < 0) {
            throw unavailable();
        }
        return value;
    }

    private static Branch.Details validateDetails(String code, String name, String address, UUID managerId) {
        try {
            if (managerId == null) {
                throw new IllegalArgumentException("Manager is required");
            }
            return new Branch.Details(code, name, address);
        } catch (IllegalArgumentException e) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch creation request.");
        }
    }

    private static ApexBankException ineligibleManager() {
        return new ApexBankException("MANAGER_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The selected Manager is unavailable for assignment.");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("BRANCH_CREATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Branch creation is temporarily unavailable.");
    }
}
