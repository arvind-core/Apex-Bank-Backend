package com.apexbank.modules.auth.application.registration.context;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RegistrationContext {

    private static final int VERSION = 1;

    private static final String FINGERPRINT_SCHEMA =
            "REGISTER_CUSTOMER_V1";

    private static final Set<String> CONTEXT_FIELDS =
            Set.of(
                    "version",
                    "loginId",
                    "passwordHash",
                    "fullName",
                    "dateOfBirth",
                    "email",
                    "phoneNumber",
                    "nickname",
                    "address"
            );

    private static final Set<String> ADDRESS_FIELDS =
            Set.of(
                    "line1",
                    "line2",
                    "city",
                    "state",
                    "postalCode",
                    "country"
            );

    private static final Pattern ARGON2ID_PATTERN =
            Pattern.compile(
                    "\\$argon2id\\$v=19"
                            + "\\$m=19456,t=2,p=1"
                            + "\\$([A-Za-z0-9+/]{22})"
                            + "\\$([A-Za-z0-9+/]{43})"
            );

    private final String loginId;

    private final String passwordHash;

    private final Profile profile;

    private RegistrationContext(
            String loginId,
            String passwordHash,
            Profile profile
    ) {
        this.loginId = loginId;
        this.passwordHash = passwordHash;
        this.profile = profile;
    }

    // Context creation

    public static RegistrationContext create(
            NormalizedIdentity identity,
            String passwordHash,
            CustomerIdentityService customerIdentityService
    ) {
        if (identity == null) {
            throw invalidContext();
        }

        return validated(
                identity.loginId(),
                passwordHash,
                identity.profile(),
                customerIdentityService
        );
    }

    private static RegistrationContext validated(
            String loginId,
            String passwordHash,
            Profile profile,
            CustomerIdentityService customerIdentityService
    ) {
        if (!UserAccount.normalizeLoginId(loginId)
                .equals(loginId)) {

            throw invalidContext();
        }

        if (profile == null
                || !profile.equals(
                customerIdentityService
                        .normalizeProfile(profile)
        )) {

            throw invalidContext();
        }

        validatePasswordHash(passwordHash);

        return new RegistrationContext(
                loginId,
                passwordHash,
                profile
        );
    }

    // JSON serialization

    public Map<String, Object> toPayload() {

        Address address = profile.address();

        Map<String, Object> addressPayload =
                new LinkedHashMap<>();

        addressPayload.put("line1", address.line1());
        addressPayload.put("line2", address.line2());
        addressPayload.put("city", address.city());
        addressPayload.put("state", address.state());
        addressPayload.put("postalCode", address.postalCode());
        addressPayload.put("country", address.country());

        Map<String, Object> payload =
                new LinkedHashMap<>();

        payload.put("version", VERSION);
        payload.put("loginId", loginId);
        payload.put("passwordHash", passwordHash);
        payload.put("fullName", profile.fullName());
        payload.put(
                "dateOfBirth",
                profile.dateOfBirth().toString()
        );
        payload.put("email", profile.email());
        payload.put("phoneNumber", profile.phoneNumber());
        payload.put("nickname", profile.nickname());
        payload.put(
                "address",
                Collections.unmodifiableMap(addressPayload)
        );

        return Collections.unmodifiableMap(payload);
    }

    // Strict JSON deserialization

    static RegistrationContext fromPayload(
            Map<String, Object> payload,
            CustomerIdentityService customerIdentityService
    ) {
        if (payload == null
                || !payload.keySet().equals(CONTEXT_FIELDS)
                || !isSupportedVersion(payload.get("version"))) {

            throw invalidContext();
        }

        Object rawAddress = payload.get("address");

        if (!(rawAddress instanceof Map<?, ?> addressPayload)
                || !addressPayload.keySet().equals(ADDRESS_FIELDS)) {

            throw invalidContext();
        }

        Address address = new Address(
                requireText(addressPayload, "line1"),
                nullableText(addressPayload, "line2"),
                requireText(addressPayload, "city"),
                requireText(addressPayload, "state"),
                requireText(addressPayload, "postalCode"),
                requireText(addressPayload, "country")
        );

        Profile profile = new Profile(
                requireText(payload, "fullName"),
                requireDate(payload, "dateOfBirth"),
                requireText(payload, "email"),
                requireText(payload, "phoneNumber"),
                address,
                nullableText(payload, "nickname")
        );

        return validated(
                requireText(payload, "loginId"),
                requireText(payload, "passwordHash"),
                profile,
                customerIdentityService
        );
    }

    private static boolean isSupportedVersion(Object value) {

        return Integer.valueOf(VERSION).equals(value)
                || Long.valueOf(VERSION).equals(value)
                || BigInteger.valueOf(VERSION).equals(value);
    }

    private static String requireText(
            Map<?, ?> payload,
            String field
    ) {
        Object value = payload.get(field);

        if (!(value instanceof String text)
                || text.isBlank()
                || hasMalformedUnicode(text)) {

            throw invalidContext();
        }

        return text;
    }

    private static String nullableText(
            Map<?, ?> payload,
            String field
    ) {
        if (payload.get(field) == null) {
            return null;
        }

        return requireText(payload, field);
    }

    private static LocalDate requireDate(
            Map<?, ?> payload,
            String field
    ) {
        String value = requireText(payload, field);

        try {

            LocalDate date = LocalDate.parse(value);

            if (!date.toString().equals(value)) {
                throw invalidContext();
            }

            return date;

        } catch (DateTimeParseException exception) {

            throw invalidContext();
        }
    }

    private static boolean hasMalformedUnicode(String text) {

        return text.codePoints().anyMatch(
                codePoint ->
                        codePoint >= Character.MIN_SURROGATE
                                && codePoint <= Character.MAX_SURROGATE
        );
    }

    // Password hash format validation

    private static void validatePasswordHash(String passwordHash) {

        if (passwordHash == null
                || passwordHash.length() > 256) {

            throw invalidContext();
        }

        Matcher matcher = ARGON2ID_PATTERN.matcher(passwordHash);

        if (!matcher.matches()
                || !isCanonicalBase64(matcher.group(1), 16)
                || !isCanonicalBase64(matcher.group(2), 32)) {

            throw invalidContext();
        }
    }

    private static boolean isCanonicalBase64(
            String value,
            int expectedLength
    ) {
        try {

            byte[] decoded =
                    Base64.getDecoder().decode(value);

            return decoded.length == expectedLength
                    && Base64.getEncoder()
                    .withoutPadding()
                    .encodeToString(decoded)
                    .equals(value);

        } catch (IllegalArgumentException exception) {

            return false;
        }
    }

    // Immutable request binding

    public String fingerprint(UUID challengeReference) {

        if (challengeReference == null) {
            throw invalidContext();
        }

        Address address = profile.address();

        RequestFingerprint.Builder builder =
                RequestFingerprint.builder(FINGERPRINT_SCHEMA)
                        .longValue("version", VERSION)
                        .uuid("challengeReference", challengeReference)
                        .text("loginId", loginId)
                        .text("passwordHash", passwordHash)
                        .text("fullName", profile.fullName())
                        .text(
                                "dateOfBirth",
                                profile.dateOfBirth().toString()
                        )
                        .text("email", profile.email())
                        .text("phoneNumber", profile.phoneNumber())
                        .text("address.line1", address.line1())
                        .text("address.city", address.city())
                        .text("address.state", address.state())
                        .text(
                                "address.postalCode",
                                address.postalCode()
                        )
                        .text("address.country", address.country());

        addNullableText(
                builder,
                "nickname",
                profile.nickname()
        );

        addNullableText(
                builder,
                "address.line2",
                address.line2()
        );

        return builder.build().digest();
    }

    private static void addNullableText(
            RequestFingerprint.Builder builder,
            String field,
            String value
    ) {
        if (value == null) {

            builder.absent(field);

        } else {

            builder.text(field, value);
        }
    }

    // Authoritative challenge context validation

    public static RegistrationContext requireBoundContext(
            OtpChallenge challenge,
            CustomerIdentityService customerIdentityService
    ) {
        if (challenge == null
                || challenge.getPurpose()
                != OtpPurpose.REGISTER_CUSTOMER
                || challenge.getUserAccount() != null) {

            throw invalidContext();
        }

        RegistrationContext context = fromPayload(
                challenge.getContextPayload(),
                customerIdentityService
        );

        if (!context.profile().email()
                .equals(challenge.getTargetEmail())
                || !context.fingerprint(
                challenge.getChallengeReference()
        ).equals(challenge.getRequestFingerprint())) {

            throw invalidContext();
        }

        return context;
    }

    // Accessors

    public String loginId() {
        return loginId;
    }

    public String passwordHash() {
        return passwordHash;
    }

    public Profile profile() {
        return profile;
    }

    private static IllegalArgumentException invalidContext() {

        return new IllegalArgumentException(
                "Invalid registration context"
        );
    }

    @Override
    public String toString() {

        return "RegistrationContext[REDACTED]";
    }
}