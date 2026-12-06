package com.apexbank.modules.customer.application.identity;

import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.customer.domain.identity.CustomerAddress;
import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.persistence.preferences.CustomerPreferencesRepository;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class CustomerIdentityService {

    private final CustomerRepository customerRepository;

    private final CustomerPreferencesRepository customerPreferencesRepository;

    private final Validator validator;
    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID create(
            UUID userAccountId,
            Profile profile,
            boolean marketingEmailEnabled,
            boolean nonCriticalTelegramEnabled
    ) {
        Objects.requireNonNull(
                userAccountId,
                "userAccountId must not be null"
        );

        Objects.requireNonNull(
                profile, "profile must not be null"
        );

        Address address = Objects.requireNonNull(
                profile.address(),
                "address must not be null"
        );

        String normalizedEmail = Customer.normalizeEmail(profile.email());

        if (!validator.validate(
                new EmailAddress(normalizedEmail)
        ).isEmpty()) {
            throw new IllegalArgumentException(
                    "Invalid customer profile field: email"
            );
        }

        CustomerAddress customerAddress =
                CustomerAddress.create(
                        address.line1(),
                        address.line2(),
                        address.city(),
                        address.state(),
                        address.postalCode(),
                        address.country()
                );

        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        Customer customer = Customer.create(
                userAccountId,
                profile.fullName(),
                profile.dateOfBirth(),
                normalizedEmail,
                profile.phoneNumber(),
                customerAddress,
                profile.nickname(),
                now
        );

        Customer savedCustomer =
                customerRepository.saveAndFlush(customer);

        CustomerPreferences preferences =
                CustomerPreferences.create(
                        savedCustomer,
                        marketingEmailEnabled,
                        nonCriticalTelegramEnabled,
                        now
                );

        customerPreferencesRepository
                .saveAndFlush(preferences);

        return savedCustomer.getId();
    }

    @Transactional(readOnly = true)
    public Optional<UUID> findCustomerIdByUserAccountId(UUID userAccountId) {
        Objects.requireNonNull(
                userAccountId,
                "userAccountId must not be null"
        );

        return customerRepository
                .findByUserAccountId(userAccountId)
                .map(Customer::getId);
    }

    @Transactional(readOnly = true)
    public boolean existsByCustomerId(UUID customerId) {

        Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        return customerRepository.existsById(customerId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public String requirePhoneNumberForUpdate(UUID customerId) {

        if (TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()) {

            throw new IllegalTransactionStateException(
                    "Customer identity lookup requires "
                            + "a writable transaction"
            );
        }

        Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        Customer customer = customerRepository
                .findByIdForUpdate(customerId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Customer does not exist"
                ));

        return Customer.validatePhoneNumber(
                customer.getPhoneNumber()
        );
    }

    @Transactional(readOnly = true)
    public boolean existsByEmail(String email) {
        return customerRepository.existsByEmailIgnoreCase(
                Customer.normalizeEmail(email)
        );
    }

    @Transactional(readOnly = true)
    public boolean existsByPhoneNumber(String phoneNumber) {
        return customerRepository.existsByPhoneNumber(
                Customer.validatePhoneNumber(phoneNumber)
        );
    }

    private record EmailAddress(@Email String value) {
    }

    public record Profile(
            String fullName,
            LocalDate dateOfBirth,
            String email,
            String phoneNumber,
            Address address,
            String nickname
    ) {
        @Override
        public String toString() {
            return "CustomerProfile[REDACTED]";
        }
    }

    public record Address(
            String line1,
            String line2,
            String city,
            String state,
            String postalCode,
            String country
    ) {
        @Override
        public String toString() {
            return "CustomerAddress[REDACTED]";
        }
    }
}