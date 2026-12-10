package com.apexbank.modules.auth.application.registration;

import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.persistence.preferences.CustomerPreferencesRepository;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class RegistrationIdentityValidatorTest {

    private static final Instant NOW =
            Instant.parse("2026-12-07T10:00:00Z");

    private static final String PASSWORD =
            "test registration password";

    private final UserAccountRepository users =
            mock(UserAccountRepository.class);

    private final CustomerRepository customers =
            mock(CustomerRepository.class);

    private final CustomerPreferencesRepository preferences =
            mock(CustomerPreferencesRepository.class);

    private final ValidatorFactory validatorFactory =
            Validation.buildDefaultValidatorFactory();

    private final CustomerIdentityService customerIdentityService =
            new CustomerIdentityService(
                    customers,
                    preferences,
                    validatorFactory.getValidator(),
                    Clock.fixed(NOW, ZoneOffset.UTC)
            );

    private final RegistrationIdentityValidator validator =
            new RegistrationIdentityValidator(
                    users,
                    customerIdentityService
            );

    @AfterEach
    void closeValidatorFactory() {
        validatorFactory.close();
    }

    @Test
    void normalizesRegistrationWithoutPersistingIdentity() {

        var identity = validator.normalize(
                validInput()
        );

        assertThat(identity.loginId())
                .isEqualTo("ExampleCustomer");

        Profile profile = identity.profile();

        assertThat(profile.fullName())
                .isEqualTo("Example Customer");

        assertThat(profile.email())
                .isEqualTo("customer@example.com");

        assertThat(profile.phoneNumber())
                .isEqualTo("9876543210");

        assertThat(profile.dateOfBirth())
                .isEqualTo(LocalDate.of(2000, 1, 15));

        assertThat(profile.nickname())
                .isEqualTo("Example");

        assertThat(profile.address())
                .isEqualTo(new Address(
                        "Example Road",
                        null,
                        "Bengaluru",
                        "Karnataka",
                        "560001",
                        "IN"
                ));

        verifyNoInteractions(
                users,
                customers,
                preferences
        );
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "\t",
            "invalid\nlogin"
    })
    void rejectsInvalidLoginIds(String loginId) {

        assertError(
                () -> validator.normalize(
                        new RegistrationInput(
                                loginId,
                                PASSWORD,
                                validProfile()
                        )
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );

        verifyNoInteractions(users, customers, preferences);
    }

    @Test
    void rejectsOversizedLoginId() {

        assertError(
                () -> validator.normalize(
                        new RegistrationInput(
                                "a".repeat(65),
                                PASSWORD,
                                validProfile()
                        )
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @Test
    void rejectsMissingRegistrationInputAndProfile() {

        assertError(
                () -> validator.normalize(null),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );

        assertError(
                () -> validator.normalize(
                        new RegistrationInput(
                                "ExampleCustomer",
                                PASSWORD,
                                null
                        )
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "invalid",
            "customer@@example.com",
            "@example.com",
            "customer name@example.com"
    })
    void rejectsInvalidEmail(String email) {

        Profile profile = validProfile();

        Profile invalid = new Profile(
                profile.fullName(),
                profile.dateOfBirth(),
                email,
                profile.phoneNumber(),
                profile.address(),
                profile.nickname()
        );

        assertError(
                () -> validator.normalize(
                        inputWithProfile(invalid)
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "5123456789",
            "+919876543210",
            "987654321",
            "98765432101",
            " 9876543210"
    })
    void rejectsInvalidMobileNumber(String phone) {

        Profile profile = validProfile();

        Profile invalid = new Profile(
                profile.fullName(),
                profile.dateOfBirth(),
                profile.email(),
                phone,
                profile.address(),
                profile.nickname()
        );

        assertError(
                () -> validator.normalize(
                        inputWithProfile(invalid)
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @Test
    void rejectsMissingOrFutureDateOfBirth() {

        Profile profile = validProfile();

        for (LocalDate date : new LocalDate[]{
                null,
                LocalDate.of(2026, 12, 8)
        }) {

            Profile invalid = new Profile(
                    profile.fullName(),
                    date,
                    profile.email(),
                    profile.phoneNumber(),
                    profile.address(),
                    profile.nickname()
            );

            assertError(
                    () -> validator.normalize(
                            inputWithProfile(invalid)
                    ),
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST
            );
        }
    }

    @Test
    void rejectsInvalidAddress() {

        Profile profile = validProfile();

        Profile invalid = new Profile(
                profile.fullName(),
                profile.dateOfBirth(),
                profile.email(),
                profile.phoneNumber(),
                new Address(
                        "Example Road",
                        null,
                        "Bengaluru",
                        "Karnataka",
                        "560001",
                        "INVALID"
                ),
                profile.nickname()
        );

        assertError(
                () -> validator.normalize(
                        inputWithProfile(invalid)
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @Test
    void rejectsMalformedUnicodeInProfile() {

        Profile profile = validProfile();

        String malformedName = "Customer"
                + Character.MIN_HIGH_SURROGATE;

        Profile invalid = new Profile(
                malformedName,
                profile.dateOfBirth(),
                profile.email(),
                profile.phoneNumber(),
                profile.address(),
                profile.nickname()
        );

        assertError(
                () -> validator.normalize(
                        inputWithProfile(invalid)
                ),
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST
        );
    }

    @Test
    void checksNormalizedIdentifiersForUniqueness() {

        var identity = validator.normalize(validInput());

        validator.requireAvailableIdentifiers(identity);

        verify(users)
                .existsByLoginId("ExampleCustomer");

        verify(customers)
                .existsByEmailIgnoreCase(
                        "customer@example.com"
                );

        verify(customers)
                .existsByPhoneNumber("9876543210");

        verifyNoMoreInteractions(users, customers);
        verifyNoInteractions(preferences);
    }

    @Test
    void rejectsExistingLoginId() {

        when(users.existsByLoginId("ExampleCustomer"))
                .thenReturn(true);

        var identity = validator.normalize(validInput());

        assertError(
                () -> validator.requireAvailableIdentifiers(identity),
                "LOGIN_ID_ALREADY_IN_USE",
                HttpStatus.CONFLICT
        );

        verifyNoInteractions(preferences);
    }

    @Test
    void rejectsExistingEmail() {

        when(customers.existsByEmailIgnoreCase(
                "customer@example.com"
        )).thenReturn(true);

        var identity = validator.normalize(validInput());

        assertError(
                () -> validator.requireAvailableIdentifiers(identity),
                "EMAIL_ALREADY_IN_USE",
                HttpStatus.CONFLICT
        );

        verifyNoInteractions(preferences);
    }

    @Test
    void rejectsExistingMobileNumber() {

        when(customers.existsByPhoneNumber(
                "9876543210"
        )).thenReturn(true);

        var identity = validator.normalize(validInput());

        assertError(
                () -> validator.requireAvailableIdentifiers(identity),
                "MOBILE_NUMBER_ALREADY_IN_USE",
                HttpStatus.CONFLICT
        );

        verifyNoInteractions(preferences);
    }

    @Test
    void registrationInputAndIdentityRedactSensitiveValues() {

        RegistrationInput input = validInput();

        var identity = validator.normalize(input);

        assertThat(input.toString())
                .doesNotContain(
                        PASSWORD,
                        "ExampleCustomer",
                        "9876543210"
                );

        assertThat(identity.toString())
                .doesNotContain(
                        "customer@example.com",
                        "ExampleCustomer",
                        "9876543210"
                );
    }

    private static RegistrationInput validInput() {

        return new RegistrationInput(
                "  ExampleCustomer  ",
                PASSWORD,
                validProfile()
        );
    }

    private static RegistrationInput inputWithProfile(
            Profile profile
    ) {
        return new RegistrationInput(
                "ExampleCustomer",
                PASSWORD,
                profile
        );
    }

    private static Profile validProfile() {

        return new Profile(
                "  Example Customer  ",
                LocalDate.of(2000, 1, 15),
                "  CUSTOMER@Example.com  ",
                "9876543210",
                new Address(
                        "  Example Road  ",
                        null,
                        " Bengaluru ",
                        " Karnataka ",
                        "560001",
                        "in"
                ),
                "  Example  "
        );
    }

    private static void assertError(
            Runnable operation,
            String code,
            HttpStatus status
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(code);

                            assertThat(exception.getStatus())
                                    .isEqualTo(status);
                        }
                );
    }
}