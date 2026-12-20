package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Resolves a destination only from the currently eligible role-specific identity. */
@Service
@RequiredArgsConstructor
public class AuthenticationEmailResolver {

    private final IdentityEligibilityService eligibilityService;
    private final CustomerIdentityService customerIdentityService;
    private final EmployeeRepository employeeRepository;
    private final PendingEmployeeProvisioningStore pending;
    private final Validator validator;

    /**
     * The caller must hold the authoritative user_account row lock in the
     * current transaction. All authentication-relevant identity writers must
     * follow the same account-before-identity locking protocol.
     */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<String> resolve(UserAccount account) {
        return resolveDestination(account).map(Destination::email);
    }

    /** Resolves the authoritative destination and employee binding under the account lock. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<Destination> resolveDestination(UserAccount account) {
        if (!eligibilityService.isEligible(account)) {
            return Optional.empty();
        }
        return switch (account.getRole()) {
            case CUSTOMER -> customerIdentityService.findPrimaryEmailByUserAccountId(account.getId())
                    .flatMap(this::validateDestination).map(email -> new Destination(email, null));
            case MANAGER, ADMIN -> employeeRepository.findByUserAccountId(account.getId())
                    .flatMap(employee -> validateDestination(employee.getEmail())
                            .map(email -> new Destination(email, employee.getId())));
        };
    }

    public record Destination(String email, UUID employeeId) {
        @Override public String toString() { return "AuthenticationDestination[REDACTED]"; }
    }

    /** The account lock protects the employee binding and pending state. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<RecoveryDestination> resolveEmployeeRecovery(UserAccount account) {
        if (account == null || !account.getRole().isEmployee() || !eligibilityService.isEligible(account)) {
            return Optional.empty();
        }
        return employeeRepository.findByUserAccountId(account.getId())
                .filter(employee -> !pending.exists(employee.getId()))
                .flatMap(employee -> validateDestination(employee.getEmail()).map(email ->
                        new RecoveryDestination(email, employee.getId(), employee.getDeactivationScheduledAt())));
    }

    public record RecoveryDestination(String email, UUID employeeId, Instant deactivationDeadline) {
        public boolean isCurrentAt(Instant now) {
            return deactivationDeadline == null || now.isBefore(deactivationDeadline);
        }

        @Override public String toString() { return "EmployeeRecoveryDestination[REDACTED]"; }
    }

    private Optional<String> validateDestination(String email) {
        if (email.isBlank() || email.length() > 254
                || email.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            return Optional.empty();
        }
        String normalized = email.toLowerCase(Locale.ROOT);
        if (normalized.length() > 254 || !validator.validate(new EmailAddress(normalized)).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(normalized);
    }

    private record EmailAddress(@Email String value) {
        @Override
        public String toString() {
            return "EmailAddress[REDACTED]";
        }
    }
}
