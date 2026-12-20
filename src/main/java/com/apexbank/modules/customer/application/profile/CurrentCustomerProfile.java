package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess.Metadata;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CurrentCustomerProfile {
    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;
    private final ProfilePhotoStore photos;
    private final ProfilePhotoAccess access;
    private final TransactionTemplate readTransaction;

    public CurrentCustomerProfile(CustomerProfileIdentity identities, CustomerRepository customers,
                                  ProfilePhotoStore photos, ProfilePhotoAccess access,
                                  PlatformTransactionManager transactions) {
        this.identities = identities;
        this.customers = customers;
        this.photos = photos;
        this.access = access;
        readTransaction = new TransactionTemplate(transactions);
        readTransaction.setReadOnly(true);
        readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Profile read(AuthenticatedIdentity identity) {
        var snapshot = java.util.Objects.requireNonNull(readTransaction.execute(status -> snapshot(identity)));
        Metadata photo = snapshot.revision() == null ? Metadata.unavailable() : access.self(identity, snapshot.revision());
        return new Profile(snapshot.customerId(), snapshot.userId(), snapshot.fullName(), snapshot.dateOfBirth(),
                snapshot.email(), snapshot.mobileNumber(), snapshot.address(), snapshot.nickname(), snapshot.telegram(), photo);
    }

    private Snapshot snapshot(AuthenticatedIdentity identity) {
        String loginId = identities.requireEligibleCustomer(identity);
        var customer = customers.findByUserAccountId(identity.userId())
                .orElseThrow(() -> new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                        "Authentication failed."));
        var photo = customer.getProfilePhotoObjectKey() == null ? null
                : photos.findByCustomer(customer.getId()).map(ProfilePhotoStore.State::photo).orElse(null);
        if (customer.getProfilePhotoObjectKey() != null && photo == null) {
            throw new ApexBankException("INTERNAL_SERVER_ERROR", HttpStatus.INTERNAL_SERVER_ERROR,
                    "An unexpected error occurred. Please try again later.");
        }

        var address = customer.getAddress();
        return new Snapshot(customer.getId(), loginId, customer.getFullName(), customer.getDateOfBirth(),
                customer.getEmail(), customer.getPhoneNumber(),
                new Address(address.getLine1(), address.getLine2(), address.getCity(), address.getState(),
                        address.getPostalCode(), address.getCountry()),
                customer.getNickname(), new Telegram(customer.getTelegramChatId() != null),
                photo == null ? null : photo.revision());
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
            Metadata profilePhoto
    ) {
        @Override
        public String toString() {
            return "CustomerProfile[REDACTED]";
        }
    }

    public record Telegram(boolean linked) {}

    private record Snapshot(UUID customerId, String userId, String fullName, LocalDate dateOfBirth, String email,
                            String mobileNumber, Address address, String nickname, Telegram telegram, UUID revision) {
        @Override
        public String toString() {
            return "CustomerProfileSnapshot[REDACTED]";
        }
    }
}
