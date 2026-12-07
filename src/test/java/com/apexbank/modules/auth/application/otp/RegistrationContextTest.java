package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.persistence.preferences.CustomerPreferencesRepository;
import com.apexbank.shared.security.PasswordEncoderConfig;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RegistrationContextTest {

    private static final Instant NOW =
            Instant.parse("2026-12-07T10:00:00Z");

    private static final String PASSWORD =
            "test registration password";

    private static final PasswordEncoder ENCODER =
            new PasswordEncoderConfig().passwordEncoder();

    private static final String PASSWORD_HASH =
            ENCODER.encode(PASSWORD);

    private final ValidatorFactory validatorFactory =
            Validation.buildDefaultValidatorFactory();

    private final CustomerIdentityService customerIdentityService =
            new CustomerIdentityService(
                    mock(CustomerRepository.class),
                    mock(CustomerPreferencesRepository.class),
                    validatorFactory.getValidator(),
                    Clock.fixed(NOW, ZoneOffset.UTC)
            );

    @AfterEach
    void closeValidatorFactory() {
        validatorFactory.close();
    }

    @Test
    void roundTripsVersionedRegistrationContext() {

        RegistrationContext original = context();

        Map<String, Object> payload =
                original.toPayload();

        RegistrationContext restored =
                RegistrationContext.fromPayload(
                        payload,
                        customerIdentityService
                );

        assertThat(restored.loginId())
                .isEqualTo(original.loginId());

        assertThat(restored.passwordHash())
                .isEqualTo(PASSWORD_HASH);

        assertThat(restored.profile())
                .isEqualTo(original.profile());

        assertThat(restored.toPayload())
                .isEqualTo(payload);

        assertThat(payload)
                .containsEntry("version", 1)
                .containsEntry("nickname", null)
                .doesNotContainKeys(
                        "password",
                        "otp",
                        "code",
                        "accessToken",
                        "refreshToken"
                );

        assertThat(ENCODER.matches(
                PASSWORD,
                restored.passwordHash()
        )).isTrue();
    }

    @Test
    void payloadIsRecursivelyImmutable() {

        Map<String, Object> payload =
                context().toPayload();

        assertThatThrownBy(() ->
                payload.put("loginId", "replacement")
        ).isInstanceOf(
                UnsupportedOperationException.class
        );

        assertThatThrownBy(() ->
                addressPayload(payload).put("city", "Mumbai")
        ).isInstanceOf(
                UnsupportedOperationException.class
        );
    }

    @Test
    void fingerprintIsDeterministicAndChallengeSpecific() {

        RegistrationContext context = context();

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        String fingerprint = context.fingerprint(first);

        assertThat(fingerprint)
                .matches("[0-9a-f]{64}");

        assertThat(context.fingerprint(first))
                .isEqualTo(fingerprint);

        assertThat(context.fingerprint(second))
                .isNotEqualTo(fingerprint);

        RegistrationContext restored =
                RegistrationContext.fromPayload(
                        context.toPayload(),
                        customerIdentityService
                );

        assertThat(restored.fingerprint(first))
                .isEqualTo(fingerprint);
    }

    @Test
    void bindsSaltedPasswordHash() {

        RegistrationContext original = context();

        RegistrationContext replacement =
                RegistrationContext.create(
                        identity(),
                        ENCODER.encode(PASSWORD),
                        customerIdentityService
                );

        UUID reference = UUID.randomUUID();

        assertThat(replacement.passwordHash())
                .isNotEqualTo(original.passwordHash());

        assertThat(replacement.fingerprint(reference))
                .isNotEqualTo(
                        original.fingerprint(reference)
                );
    }

    @ParameterizedTest
    @MethodSource("validFieldReplacements")
    void changingRegistrationFieldChangesFingerprint(
            String field,
            Object value
    ) {
        RegistrationContext original = context();

        Map<String, Object> modified =
                mutablePayload();

        modified.put(field, value);

        RegistrationContext replacement =
                RegistrationContext.fromPayload(
                        modified,
                        customerIdentityService
                );

        UUID reference = UUID.randomUUID();

        assertThat(replacement.fingerprint(reference))
                .isNotEqualTo(
                        original.fingerprint(reference)
                );
    }

    static Stream<Arguments> validFieldReplacements() {

        return Stream.of(
                Arguments.of(
                        "loginId", "DifferentCustomer"
                ),
                Arguments.of(
                        "fullName", "Different Customer"
                ),
                Arguments.of(
                        "email", "different@example.com"
                ),
                Arguments.of(
                        "phoneNumber", "9876543211"
                ),
                Arguments.of(
                        "dateOfBirth", "2001-01-15"
                ),
                Arguments.of(
                        "nickname", "Nickname"
                )
        );
    }

    @ParameterizedTest
    @MethodSource("validAddressReplacements")
    void changingAddressFieldChangesFingerprint(
            String field,
            String value
    ) {
        RegistrationContext original = context();

        Map<String, Object> modified =
                mutablePayload();

        addressPayload(modified).put(field, value);

        RegistrationContext replacement =
                RegistrationContext.fromPayload(
                        modified,
                        customerIdentityService
                );

        UUID reference = UUID.randomUUID();

        assertThat(replacement.fingerprint(reference))
                .isNotEqualTo(
                        original.fingerprint(reference)
                );
    }

    static Stream<Arguments> validAddressReplacements() {

        return Stream.of(
                Arguments.of("line1", "Another Road"),
                Arguments.of("line2", "Second Floor"),
                Arguments.of("city", "Mumbai"),
                Arguments.of("state", "Maharashtra"),
                Arguments.of("postalCode", "400001"),
                Arguments.of("country", "US")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "version",
            "loginId",
            "passwordHash",
            "fullName",
            "dateOfBirth",
            "email",
            "phoneNumber",
            "nickname",
            "address"
    })
    void rejectsMissingSnapshotFields(String field) {

        Map<String, Object> payload =
                mutablePayload();

        payload.remove(field);

        assertInvalid(payload);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "line1",
            "line2",
            "city",
            "state",
            "postalCode",
            "country"
    })
    void rejectsMissingAddressFields(String field) {

        Map<String, Object> payload =
                mutablePayload();

        addressPayload(payload).remove(field);

        assertInvalid(payload);
    }

    @ParameterizedTest
    @MethodSource("invalidValues")
    void rejectsInvalidSnapshotValues(
            String field,
            Object value
    ) {
        Map<String, Object> payload =
                mutablePayload();

        payload.put(field, value);

        assertInvalid(payload);
    }

    static Stream<Arguments> invalidValues() {

        return Stream.of(
                Arguments.of("version", 0),
                Arguments.of("version", 2),
                Arguments.of("version", "1"),
                Arguments.of("version", 1.0),
                Arguments.of("version", true),
                Arguments.of("version", null),
                Arguments.of("loginId", " ExampleCustomer "),
                Arguments.of("loginId", ""),
                Arguments.of("loginId", null),
                Arguments.of("email", "CUSTOMER@example.com"),
                Arguments.of("phoneNumber", 9876543210L),
                Arguments.of("phoneNumber", "5123456789"),
                Arguments.of("fullName", " "),
                Arguments.of("dateOfBirth", "2000-02-30"),
                Arguments.of("dateOfBirth", "2099-01-01"),
                Arguments.of("passwordHash", PASSWORD),
                Arguments.of("passwordHash", null),
                Arguments.of("nickname", false),
                Arguments.of("address", "Example Road"),
                Arguments.of("address", null)
        );
    }

    @Test
    void rejectsUnexpectedSnapshotAndAddressFields() {

        Map<String, Object> payload =
                mutablePayload();

        payload.put("password", PASSWORD);

        assertInvalid(payload);

        Map<String, Object> second =
                mutablePayload();

        addressPayload(second).put(
                "unexpected",
                "unexpected value"
        );

        assertInvalid(second);
    }

    @Test
    void rejectsMissingContext() {

        assertInvalid(null);
    }

    @Test
    void rejectsUnexpectedArgon2idWorkFactors() {

        Map<String, Object> payload =
                mutablePayload();

        payload.put(
                "passwordHash",
                PASSWORD_HASH.replace(
                        "m=19456",
                        "m=999999999"
                )
        );

        assertInvalid(payload);
    }

    @Test
    void rejectsTruncatedPasswordHash() {

        Map<String, Object> payload =
                mutablePayload();

        payload.put(
                "passwordHash",
                PASSWORD_HASH.substring(
                        0,
                        PASSWORD_HASH.length() - 1
                )
        );

        assertInvalid(payload);
    }

    @Test
    void acceptsAuthoritativeRegistrationBinding() {

        RegistrationContext registration = context();

        UUID reference = UUID.randomUUID();

        OtpChallenge challenge = challenge(
                reference,
                registration.profile().email(),
                registration.toPayload(),
                registration.fingerprint(reference)
        );

        RegistrationContext restored =
                RegistrationContext.requireBoundContext(
                        challenge,
                        customerIdentityService
                );

        assertThat(restored.toPayload())
                .isEqualTo(registration.toPayload());
    }

    @Test
    void rejectsChangedContextWithOriginalFingerprint() {

        RegistrationContext registration = context();

        UUID reference = UUID.randomUUID();

        Map<String, Object> modified =
                mutablePayload();

        modified.put("fullName", "Modified Customer");

        OtpChallenge challenge = challenge(
                reference,
                registration.profile().email(),
                modified,
                registration.fingerprint(reference)
        );

        assertInvalidBinding(challenge);
    }

    @Test
    void rejectsFingerprintFromAnotherChallenge() {

        RegistrationContext registration = context();

        OtpChallenge challenge = challenge(
                UUID.randomUUID(),
                registration.profile().email(),
                registration.toPayload(),
                registration.fingerprint(UUID.randomUUID())
        );

        assertInvalidBinding(challenge);
    }

    @Test
    void rejectsDifferentDeliveryDestination() {

        RegistrationContext registration = context();

        UUID reference = UUID.randomUUID();

        OtpChallenge challenge = challenge(
                reference,
                "different@example.com",
                registration.toPayload(),
                registration.fingerprint(reference)
        );

        assertInvalidBinding(challenge);
    }

    @Test
    void rejectsMissingFingerprint() {

        RegistrationContext registration = context();

        OtpChallenge challenge = challenge(
                UUID.randomUUID(),
                registration.profile().email(),
                registration.toPayload(),
                null
        );

        assertInvalidBinding(challenge);
    }

    @Test
    void redactsSensitiveContextValues() {

        assertThat(context().toString())
                .doesNotContain(
                        PASSWORD,
                        PASSWORD_HASH,
                        "ExampleCustomer",
                        "customer@example.com",
                        "9876543210"
                );
    }

    private RegistrationContext context() {

        return RegistrationContext.create(
                identity(),
                PASSWORD_HASH,
                customerIdentityService
        );
    }

    private static
    RegistrationIdentityValidator.NormalizedIdentity identity() {

        return new RegistrationIdentityValidator.NormalizedIdentity(
                "ExampleCustomer",
                new Profile(
                        "Example Customer",
                        LocalDate.of(2000, 1, 15),
                        "customer@example.com",
                        "9876543210",
                        new Address(
                                "Example Road",
                                null,
                                "Bengaluru",
                                "Karnataka",
                                "560001",
                                "IN"
                        ),
                        null
                )
        );
    }

    private Map<String, Object> mutablePayload() {

        Map<String, Object> payload =
                new LinkedHashMap<>(context().toPayload());

        payload.put(
                "address",
                new LinkedHashMap<>(
                        addressPayload(payload)
                )
        );

        return payload;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> addressPayload(
            Map<String, Object> payload
    ) {
        return (Map<String, Object>) payload.get("address");
    }

    private static OtpChallenge challenge(
            UUID reference,
            String email,
            Map<String, Object> payload,
            String fingerprint
    ) {
        return OtpChallenge.create(
                reference,
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                email,
                payload,
                "a".repeat(64),
                fingerprint,
                null,
                NOW.plusSeconds(300),
                NOW
        );
    }

    private void assertInvalid(
            Map<String, Object> payload
    ) {
        assertThatThrownBy(() ->
                RegistrationContext.fromPayload(
                        payload,
                        customerIdentityService
                )
        ).isInstanceOf(
                IllegalArgumentException.class
        );
    }

    private void assertInvalidBinding(
            OtpChallenge challenge
    ) {
        assertThatThrownBy(() ->
                RegistrationContext.requireBoundContext(
                        challenge,
                        customerIdentityService
                )
        ).isInstanceOf(
                IllegalArgumentException.class
        );
    }
}