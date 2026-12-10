package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UpdateCustomerNickname {
    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;
    private final Clock clock;

    @Transactional
    public Result update(AuthenticatedIdentity identity, String nickname) {
        identities.lockEligibleCustomer(identity);
        var customer = customers.findByUserAccountIdForUpdate(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
        try {
            customer.changeNickname(nickname, clock.instant().truncatedTo(ChronoUnit.MICROS));
        } catch (IllegalArgumentException invalidNickname) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid nickname.");
        }
        return new Result(customer.getId(), customer.getNickname());
    }

    public record Result(UUID customerId, String nickname) {
        @Override
        public String toString() {
            return "NicknameUpdateResult[REDACTED]";
        }
    }
}
