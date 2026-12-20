package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.RecoveryDestination;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record EmployeeRecoveryChallengeFixture(UserAccount owner, String email, Map<String, Object> context) {
    public static final String CODE = "01004729";

    public static EmployeeRecoveryChallengeFixture create(OtpPurpose purpose, Instant createdAt,
            UserAccountRepository accounts, EmployeeRepository employees, OtpRateLimiter limiter) {
        if (!purpose.isEmployeeRecovery()) {
            throw new IllegalArgumentException("Employee recovery purpose is required");
        }
        String suffix = UUID.randomUUID().toString();
        String loginId = "isolation-" + suffix;
        String email = suffix + "@example.test";
        var account = accounts.saveAndFlush(UserAccount.create(loginId, "synthetic-test-password-hash",
                UserRole.MANAGER, createdAt));
        var employee = employees.saveAndFlush(Employee.create(account, "E" + suffix.substring(0, 23),
                "Isolation Test Manager", email, createdAt));
        // Persisting the employee advances the owning account's authentication revision.
        var owner = accounts.findById(account.getId()).orElseThrow();
        String identifier = purpose == OtpPurpose.EMPLOYEE_FORGOT_USER_ID ? email : loginId;
        var identity = new OtpAbuseProtection(limiter).bindRecovery(purpose, identifier);
        var destination = new RecoveryDestination(email, employee.getId(), null);
        return new EmployeeRecoveryChallengeFixture(owner, email, EmployeeRecovery.binding(identity, owner, destination));
    }

    @Override public String toString() { return "EmployeeRecoveryChallengeFixture[REDACTED]"; }
}
