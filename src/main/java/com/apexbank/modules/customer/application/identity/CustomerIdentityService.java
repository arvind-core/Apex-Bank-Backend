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

        String normalizedEmail = normalizeAndValidateEmail(profile.email());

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

        return customerRepository.findCustomerIdByUserAccountId(userAccountId);
    }

    /** Caller must hold the authoritative user-account lock before authentication use. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public Optional<String> findPrimaryEmailByUserAccountId(UUID userAccountId) {
        Objects.requireNonNull(userAccountId, "userAccountId must not be null");
        return customerRepository.findPrimaryEmailByUserAccountId(userAccountId);
    }

    /** The caller holds the owning user account lock before locking the customer identity. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<AccountCustomer> lockAccountCustomer(UUID userAccountId) {
        return customerRepository.findByUserAccountIdForUpdate(userAccountId)
                .map(customer -> new AccountCustomer(customer.getId(), customer.getPhoneNumber()));
    }

    public record AccountCustomer(UUID customerId, String phoneNumber) {
        @Override
        public String toString() {
            return "AccountCustomer[REDACTED]";
        }
    }

    /** The caller must first lock the owning user account. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<String> lockPrimaryEmailForUpdate(UUID userAccountId, UUID customerId) {
        return customerRepository.findByUserAccountIdForUpdate(userAccountId)
                .filter(customer -> customer.getId().equals(customerId))
                .map(Customer::getEmail);
    }

    /** Updates the customer already locked in the caller's account-before-customer transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceLockedPrimaryEmail(UUID userAccountId, UUID customerId, String email) {
        var customer = customerRepository.findById(customerId)
                .filter(row -> row.getUserAccountId().equals(userAccountId))
                .orElseThrow(() -> new IllegalTransactionStateException("Locked customer association is missing"));
        customer.replacePrimaryEmail(normalizeAndValidateEmail(email), clock.instant().truncatedTo(ChronoUnit.MICROS));
        customerRepository.flush();
    }

    public static String validateMobileNumber(String mobileNumber) {
        return Customer.validatePhoneNumber(mobileNumber);
    }

    /** The caller holds the owning user account and customer locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceLockedMobileNumber(UUID userAccountId, UUID customerId, String mobileNumber) {
        var customer = customerRepository.findById(customerId)
                .filter(row -> row.getUserAccountId().equals(userAccountId))
                .orElseThrow(() -> new IllegalTransactionStateException("Locked customer association is missing"));
        customer.replaceMobileNumber(mobileNumber, clock.instant().truncatedTo(ChronoUnit.MICROS));
        customerRepository.flush();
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

    /** Preliminary lookup. Authentication callers must revalidate under the account lock. */
    @Transactional(readOnly = true)
    public Optional<UUID> findUserAccountIdByPrimaryEmail(String email) {
        return customerRepository.findUserAccountIdByEmail(email);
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

    public Profile normalizeProfile(Profile profile) {

        if (profile == null
                || profile.address() == null
                || profile.dateOfBirth() == null) {

            throw new IllegalArgumentException(
                    "Required customer profile information is missing"
            );
        }

        Address address = profile.address();

        CustomerAddress normalizedAddress =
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

        return new Profile(
                Customer.normalizeFullName(
                        profile.fullName()
                ),
                Customer.validateDateOfBirth(
                        profile.dateOfBirth(),
                        now
                ),
                normalizeAndValidateEmail(
                        profile.email()
                ),
                Customer.validatePhoneNumber(
                        profile.phoneNumber()
                ),
                new Address(
                        normalizedAddress.getLine1(),
                        normalizedAddress.getLine2(),
                        normalizedAddress.getCity(),
                        normalizedAddress.getState(),
                        normalizedAddress.getPostalCode(),
                        normalizedAddress.getCountry()
                ),
                Customer.normalizeNickname(
                        profile.nickname()
                )
        );
    }

    public String normalizeAndValidateEmail(String email) {

        String normalizedEmail =
                Customer.normalizeEmail(email);

        if (!validator.validate(
                new EmailAddress(normalizedEmail)
        ).isEmpty()) {

            throw new IllegalArgumentException(
                    "Invalid customer profile field: email"
            );
        }

        return normalizedEmail;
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