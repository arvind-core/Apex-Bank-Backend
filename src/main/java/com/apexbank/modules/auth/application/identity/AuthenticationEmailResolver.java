package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.util.Locale;
import java.util.Optional;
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
    private final Validator validator;

    /**
     * The caller must hold the authoritative user_account row lock in the
     * current transaction. All authentication-relevant identity writers must
     * follow the same account-before-identity locking protocol.
     */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<String> resolve(UserAccount account) {
        if (!eligibilityService.isEligible(account)) {
            return Optional.empty();
        }
        Optional<String> email = switch (account.getRole()) {
            case CUSTOMER -> customerIdentityService.findPrimaryEmailByUserAccountId(account.getId());
            case MANAGER, ADMIN -> employeeRepository.findByUserAccountId(account.getId())
                    .map(Employee::getEmail);
        };
        return email.flatMap(this::validateDestination);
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
