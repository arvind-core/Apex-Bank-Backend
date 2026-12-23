package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.nimbusds.jwt.SignedJWT;

import java.math.BigDecimal;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.DateTimeException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

final class JwtTokenValidator
        implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error INVALID_TOKEN =
            new OAuth2Error(
                    "invalid_token",
                    "Invalid authentication token",
                    null
            );

    private static final UUID NIL_UUID =
            new UUID(0L, 0L);

    private final JwtTokenType tokenType;
    private final Clock clock;
    private final boolean allowExpired;

    JwtTokenValidator(
            JwtTokenType tokenType,
            Clock clock,
            boolean allowExpired
    ) {
        this.tokenType = tokenType;
        this.clock = clock;
        this.allowExpired = allowExpired;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {

        try {
            if (isValid(jwt)) {
                return OAuth2TokenValidatorResult.success();
            }

        } catch (ParseException
                 | IllegalArgumentException
                 | ArithmeticException
                 | DateTimeException exception) {

            // Untrusted token content must never appear
            // in validation diagnostics.
        }

        return OAuth2TokenValidatorResult.failure(
                INVALID_TOKEN
        );
    }

    private boolean isValid(Jwt jwt)
            throws ParseException {

        if (!"HS256".equals(jwt.getHeaders().get("alg"))
                || !"JWT".equals(jwt.getHeaders().get("typ"))) {

            return false;
        }

        // NimbusJwtDecoder has already verified the signature.
        // Inspect the original signed claims before relying on
        // Spring Security's normalized claim representations.
        Map<String, Object> claims = SignedJWT
                .parse(jwt.getTokenValue())
                .getPayload()
                .toJSONObject();

        if (claims == null || !hasExpectedClaimNames(claims)) {
            return false;
        }

        if (!JwtTokenType.ISSUER.equals(claims.get("iss"))
                || !tokenType.purpose().equals(
                claims.get("token_use")
        )
                || !hasExpectedAudience(claims.get("aud"))) {

            return false;
        }

        UUID userId = parseCanonicalUuid(
                claims.get("sub")
        );

        if (!userId.toString().equals(jwt.getSubject())) {
            return false;
        }

        if (!hasValidTimestamps(jwt, claims)) {
            return false;
        }

        return switch (tokenType) {

            case ACCESS -> hasValidRole(
                    jwt,
                    claims.get("role")
            );

            case REFRESH -> hasValidRefreshIdentity(
                    jwt,
                    claims,
                    userId
            );
        };
    }

    private boolean hasExpectedClaimNames(Map<String, Object> claims) {
        var required = tokenType.requiredClaims();
        if (claims.keySet().equals(required)) {
            return true;
        }
        if (tokenType == JwtTokenType.ACCESS && UserRole.CUSTOMER.name().equals(claims.get("role"))
                && claims.size() == required.size() + 2 && claims.keySet().containsAll(required)
                && claims.containsKey("authRevision") && claims.containsKey("customerSessionId")) {
            return authenticationRevision(claims.get("authRevision")) > 0
                    && parseCanonicalUuid(claims.get("customerSessionId")).version() == 4;
        }
        String generation = JwtTokenType.MANAGER_ACCESS_GENERATION;
        return tokenType == JwtTokenType.ACCESS && UserRole.MANAGER.name().equals(claims.get("role"))
                && claims.size() == required.size() + 1 && claims.keySet().containsAll(required)
                && claims.containsKey(generation) && isValidUserId(parseCanonicalUuid(claims.get(generation)));
    }

    private boolean hasExpectedAudience(Object audience) {

        if (audience instanceof String value) {
            return tokenType.audience().equals(value);
        }

        return audience instanceof List<?> values
                && values.equals(
                List.of(tokenType.audience())
        );
    }

    private boolean hasValidTimestamps(
            Jwt jwt,
            Map<String, Object> claims
    ) {

        Instant issuedAt = jwt.getIssuedAt();
        Instant expiresAt = jwt.getExpiresAt();

        if (issuedAt == null || expiresAt == null) {
            return false;
        }

        long rawIssuedAt = numericDate(
                claims.get("iat")
        );

        long rawExpiresAt = numericDate(
                claims.get("exp")
        );

        if (issuedAt.getEpochSecond() != rawIssuedAt
                || expiresAt.getEpochSecond() != rawExpiresAt
                || issuedAt.getNano() != 0
                || expiresAt.getNano() != 0) {

            return false;
        }

        Instant now = clock.instant();

        if (issuedAt.isBefore(Instant.EPOCH)
                || issuedAt.isAfter(now)
                || (!allowExpired && !expiresAt.isAfter(now))
                || !expiresAt.isAfter(issuedAt)) {

            return false;
        }

        return Duration.between(
                issuedAt,
                expiresAt
        ).equals(tokenType.lifetime());
    }

    private static long numericDate(Object value) {

        if (!(value instanceof Number number)) {
            throw invalidClaim();
        }

        // Reject fractional timestamps and numeric overflow.
        return new BigDecimal(
                number.toString()
        ).longValueExact();
    }

    private static boolean hasValidRole(
            Jwt jwt,
            Object value
    ) {

        if (!(value instanceof String role)) {
            return false;
        }

        UserRole userRole = UserRole.valueOf(role);

        return userRole.name().equals(
                jwt.getClaims().get("role")
        );
    }

    private static boolean hasValidRefreshIdentity(
            Jwt jwt,
            Map<String, Object> claims,
            UUID subject
    ) {

        UUID userId = parseCanonicalUuid(
                claims.get("userId")
        );

        UUID tokenId = parseCanonicalUuid(
                claims.get("tokenId")
        );

        return authenticationRevision(claims.get("authRevision"))
                == authenticationRevision(jwt.getClaims().get("authRevision"))
                && subject.equals(userId)
                && userId.toString().equals(
                jwt.getClaims().get("userId")
        )
                && tokenId.toString().equals(
                jwt.getClaims().get("tokenId")
        )
                && tokenId.version() == 4
                && tokenId.variant() == 2;
    }

    static long authenticationRevision(Object value) {
        if (!(value instanceof Integer || value instanceof Long)
                || ((Number) value).longValue() <= 0) {
            throw invalidClaim();
        }
        return ((Number) value).longValue();
    }

    private static UUID parseCanonicalUuid(Object value) {

        if (!(value instanceof String text)
                || text.length() != 36) {

            throw invalidClaim();
        }

        UUID uuid = UUID.fromString(text);

        if (!uuid.toString().equals(text)
                || !isValidUserId(uuid)) {

            throw invalidClaim();
        }

        return uuid;
    }

    static boolean isValidUserId(UUID userId) {

        return userId != null
                && !NIL_UUID.equals(userId);
    }

    private static IllegalArgumentException invalidClaim() {

        return new IllegalArgumentException(
                "Invalid JWT claim"
        );
    }
}
