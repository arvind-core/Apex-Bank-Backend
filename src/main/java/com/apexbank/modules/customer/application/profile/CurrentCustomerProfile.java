package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CurrentCustomerProfile {
    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Profile read(AuthenticatedIdentity identity) {
        String loginId = identities.requireEligibleCustomer(identity);
        var customer = customers.findByUserAccountId(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
        if (customer.getProfilePhotoObjectKey() != null) {
            throw new ApexBankException("INTERNAL_SERVER_ERROR", HttpStatus.INTERNAL_SERVER_ERROR,
                    "An unexpected error occurred. Please try again later.");
        }

        var address = customer.getAddress();
        return new Profile(customer.getId(), loginId, customer.getFullName(), customer.getDateOfBirth(),
                customer.getEmail(), customer.getPhoneNumber(),
                new Address(address.getLine1(), address.getLine2(), address.getCity(), address.getState(),
                        address.getPostalCode(), address.getCountry()),
                customer.getNickname(), new Telegram(customer.getTelegramChatId() != null), new ProfilePhoto(false));
    }

    public record Profile(
            UUID customerId,
            String userId,
            String fullName,
            LocalDate dateOfBirth,
            String email,
            String mobileNumber,
            Address address,
            String nickname,
            Telegram telegram,
            ProfilePhoto profilePhoto
    ) {
        @Override
        public String toString() {
            return "CustomerProfile[REDACTED]";
        }
    }

    public record Telegram(boolean linked) {}

    public record ProfilePhoto(boolean available) {}
}
