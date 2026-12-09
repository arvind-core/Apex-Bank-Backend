package com.apexbank.modules.auth.application.bootstrap;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.AuthenticationPasswordInput;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;

@Slf4j
public class FirstAdminProvisioningService {

    // PostgreSQL advisory lock key reserved for First Admin bootstrap.
    // ASCII representation: APEXADM1.
    // All bootstrap attempts must acquire this key before checking eligibility.
    private static final long FIRST_ADMIN_LOCK_KEY =
            0x4150455841444D31L;

    private final UserAccountRepository userAccountRepository;
    private final EmployeeRepository employeeRepository;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final Validator validator;
    private final AuditRecorder auditRecorder;

    public FirstAdminProvisioningService(
            UserAccountRepository userAccountRepository,
            EmployeeRepository employeeRepository,
            PasswordEncoder passwordEncoder,
            Clock clock,
            Validator validator,
            AuditRecorder auditRecorder
    ) {
        this.userAccountRepository = userAccountRepository;
        this.employeeRepository = employeeRepository;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.validator = validator;
        this.auditRecorder = auditRecorder;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID provision(
            String loginId,
            String password,
            String fullName,
            String employeeNumber,
            String email
    ) {
        userAccountRepository.acquireFirstAdminBootstrapLock(
                FIRST_ADMIN_LOCK_KEY
        );

        if (userAccountRepository.existsByRole(UserRole.ADMIN)) {
            throw new IllegalStateException("First Admin already exists");
        }

        String normalizedLoginId = normalizeRequired(
                loginId, 64, "loginId"
        );

        validatePassword(password);

        String normalizedFullName = normalizeRequired(
                fullName, 150, "fullName"
        );

        String normalizedEmployeeNumber = normalizeRequired(
                employeeNumber, 32, "employeeNumber"
        );

        String normalizedEmail = normalizeEmail(email);

        validateUniqueIdentity(
                normalizedLoginId,
                normalizedEmployeeNumber,
                normalizedEmail
        );

        Instant now = clock.instant();

        String passwordHash = passwordEncoder.encode(password);

        UserAccount account = UserAccount.create(
                normalizedLoginId,
                passwordHash,
                UserRole.ADMIN,
                now
        );

        UserAccount savedAccount = userAccountRepository.save(account);

        Employee employee = Employee.create(
                savedAccount,
                normalizedEmployeeNumber,
                normalizedFullName,
                normalizedEmail,
                now
        );

        employeeRepository.save(employee);

        auditRecorder.recordSystemEvent(
                "FIRST_ADMIN_BOOTSTRAPPED",
                "USER_ACCOUNT",
                savedAccount.getId().toString(),
                null,
                AuditState.status("ACTIVE"),
                null
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "FIRST_ADMIN_BOOTSTRAPPED")
                            .addKeyValue("operation", "FIRST_ADMIN_BOOTSTRAP")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("First Admin provisioning committed");
                }
            });
        }

        return savedAccount.getId();
    }

    private String normalizeRequired(
            String value,
            int maxLength,
            String field
    ) {
        if (value == null) {
            throw invalidInput(field);
        }

        String normalized = value.trim();

        if (normalized.isBlank() || normalized.length() > maxLength) {
            throw invalidInput(field);
        }

        return normalized;
    }

    private void validatePassword(String password) {
        if (!AuthenticationPasswordInput.isSupported(password) || password.isBlank()) {
            throw invalidInput("password");
        }
    }

    private String normalizeEmail(String email) {
        String normalized = normalizeRequired(
                email, 254, "email"
        ).toLowerCase(Locale.ROOT);

        if (normalized.length() > 254
                || !validator.validate(new EmailAddress(normalized)).isEmpty()) {
            throw invalidInput("email");
        }

        return normalized;
    }

    private void validateUniqueIdentity(
            String loginId,
            String employeeNumber,
            String email
    ) {
        if (userAccountRepository.existsByLoginId(loginId)) {
            throw new IllegalStateException("Login ID already exists");
        }

        if (employeeRepository.existsByEmployeeNumber(employeeNumber)) {
            throw new IllegalStateException("Employee number already exists");
        }

        if (employeeRepository.existsByEmailIgnoreCase(email)) {
            throw new IllegalStateException("Employee email already exists");
        }
    }

    private IllegalArgumentException invalidInput(String field) {
        return new IllegalArgumentException(
                "Invalid bootstrap input: " + field
        );
    }

    private record EmailAddress(@Email String value) {
    }
}
