package com.apexbank.modules.auth.application.provisioning;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.email.EmailAddressValidator;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Normalizes the exact business request that is authorized and later executed. */
@Component
public class ProvisioningIntent {
    private final Validator validator;

    ProvisioningIntent(Validator validator) {
        this.validator = validator;
    }

    public Target normalize(Operation operation, String loginId, String employeeNumber,
                            String fullName, String email, UUID employeeId) {
        if (operation == null) {
            throw invalid();
        }
        var fingerprint = RequestFingerprint.builder(operation.purpose().name());
        if (operation == Operation.REISSUE_INVITATION) {
            if (employeeId == null || loginId != null || employeeNumber != null || fullName != null || email != null) {
                throw invalid();
            }
            return new Target(operation, null, null, null, null, employeeId,
                    fingerprint.uuid("employeeId", employeeId).build());
        }
        if (employeeId != null) {
            throw invalid();
        }
        String login = UserAccount.normalizeLoginId(required(loginId, 64));
        String number = required(employeeNumber, 32);
        String name = required(fullName, 150);
        String address = required(email, 254).toLowerCase(Locale.ROOT);
        if (address.length() > 254 || address.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || !validator.validate(new EmailAddress(address)).isEmpty() || !EmailAddressValidator.isValid(address)) {
            throw invalid();
        }
        return new Target(operation, login, number, name, address, null, fingerprint
                .text("role", operation.creationRole().name()).text("loginId", login)
                .text("employeeNumber", number).text("fullName", name).text("email", address).build());
    }

    private static String required(String value, int maximum) {
        if (value == null || value.length() > 4096 || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw invalid();
        }
        String normalized = value.trim();
        if (normalized.isBlank() || normalized.length() > maximum
                || normalized.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid();
        }
        return normalized;
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid provisioning request.");
    }

    private record EmailAddress(@Email String email) { }

    public enum Operation {
        CREATE_MANAGER(OtpPurpose.ADMIN_CREATE_MANAGER, UserRole.MANAGER),
        CREATE_ADMIN(OtpPurpose.ADMIN_CREATE_ADMIN, UserRole.ADMIN),
        REISSUE_INVITATION(OtpPurpose.ADMIN_REISSUE_INVITATION, null);

        private final OtpPurpose purpose;
        private final UserRole creationRole;

        Operation(OtpPurpose purpose, UserRole creationRole) {
            this.purpose = purpose;
            this.creationRole = creationRole;
        }

        public OtpPurpose purpose() { return purpose; }
        public UserRole creationRole() { return creationRole; }
    }

    public static final class Target {
        private final Operation operation;
        private final String loginId;
        private final String employeeNumber;
        private final String fullName;
        private final String email;
        private final UUID employeeId;
        private final RequestFingerprint fingerprint;

        private Target(Operation operation, String loginId, String employeeNumber, String fullName,
                       String email, UUID employeeId, RequestFingerprint fingerprint) {
            this.operation = operation;
            this.loginId = loginId;
            this.employeeNumber = employeeNumber;
            this.fullName = fullName;
            this.email = email;
            this.employeeId = employeeId;
            this.fingerprint = fingerprint;
        }

        public Operation operation() { return operation; }
        public String loginId() { return loginId; }
        public String employeeNumber() { return employeeNumber; }
        public String fullName() { return fullName; }
        public String email() { return email; }
        public UUID employeeId() { return employeeId; }
        public RequestFingerprint fingerprint() { return fingerprint; }

        @Override public String toString() { return "ProvisioningTarget[REDACTED]"; }
    }
}
