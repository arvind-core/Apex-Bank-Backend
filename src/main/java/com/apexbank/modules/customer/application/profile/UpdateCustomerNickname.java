package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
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
    private final AuditRecorder audit;

    @Transactional
    public Result update(AuthenticatedIdentity identity, String nickname) {
        identities.lockEligibleCustomer(identity);
        var customer = customers.findByUserAccountIdForUpdate(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
        String previous = customer.getNickname();
        try {
            customer.changeNickname(nickname, clock.instant().truncatedTo(ChronoUnit.MICROS));
        } catch (IllegalArgumentException invalidNickname) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid nickname.");
        }
        if (!java.util.Objects.equals(previous, customer.getNickname())) {
            audit.recordActorOutcome(identity.userId(), identity.role(), null, "CUSTOMER_NICKNAME_CHANGED", "CUSTOMER",
                    customer.getId().toString(), AuditCommunication.user(NotificationType.PROFILE_CHANGED,
                            identity.userId(), customer.getId()));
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
