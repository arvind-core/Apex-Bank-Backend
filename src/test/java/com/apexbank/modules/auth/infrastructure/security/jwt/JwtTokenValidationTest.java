package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenValidationTest {

    private final JwtDecoder accessDecoder =
            accessDecoder(NOW);

    private final TokenOperations service =
            tokenOperations(NOW);

    // Positive controls

    @Test
    void acceptsIndependentlySignedAccessToken()
            throws Exception {

        var jwt = accessDecoder.decode(
                signAccess(accessClaims())
        );

        assertThat(jwt.getSubject())
                .isEqualTo(USER_ID.toString());

        assertThat(jwt.getClaimAsString("role"))
                .isEqualTo("CUSTOMER");
    }

    @Test
    void acceptsIndependentlySignedRefreshToken()
            throws Exception {

        var verified = service.verifyRefreshToken(
                signRefresh(refreshClaims())
        );

        assertThat(verified.userId())
                .isEqualTo(USER_ID);

        assertThat(verified.tokenId())
                .isEqualTo(TOKEN_ID);
        assertThat(verified.authRevision()).isEqualTo(7L);
    }

    @Test
    void acceptsSingletonAudienceArray()
            throws Exception {

        var access = accessClaims();

        access.put(
                "aud",
                List.of("apexbank-api")
        );

        assertThat(accessDecoder.decode(
                signAccess(access)
        ).getAudience()).containsExactly("apexbank-api");

        var refresh = refreshClaims();

        refresh.put(
                "aud",
                List.of("apexbank-session-renewal")
        );

        assertThat(service.verifyRefreshToken(
                signRefresh(refresh)
        ).userId()).isEqualTo(USER_ID);
    }

    // Deterministic expiration boundaries

    @Test
    void accessTokenIsRejectedBeforeIssuance() {

        String token = service.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertThatThrownBy(() ->
                accessDecoder(NOW.minusNanos(1))
                        .decode(token)
        ).isInstanceOf(BadJwtException.class);
    }

    @Test
    void accessTokenIsValidAtIssuance() {

        String token = service.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertThat(accessDecoder(NOW)
                .decode(token)
                .getSubject()
        ).isEqualTo(USER_ID.toString());
    }

    @Test
    void accessTokenIsValidImmediatelyBeforeExpiration() {

        String token = service.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertThat(accessDecoder(
                NOW.plusSeconds(300).minusNanos(1)
        ).decode(token).getSubject())
                .isEqualTo(USER_ID.toString());
    }

    @Test
    void accessTokenExpiresExactlyAtFiveMinutes() {

        String token = service.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertThatThrownBy(() ->
                accessDecoder(NOW.plusSeconds(300))
                        .decode(token)
        ).isInstanceOf(BadJwtException.class);

        assertThatThrownBy(() ->
                accessDecoder(NOW.plusSeconds(301))
                        .decode(token)
        ).isInstanceOf(BadJwtException.class);
    }

    @Test
    void refreshTokenIsRejectedBeforeIssuance() {

        String token = service.issueRefreshToken(
                USER_ID, 7L
        ).tokenValue();

        assertThatThrownBy(() ->
                tokenOperations(NOW.minusNanos(1))
                        .verifyRefreshToken(token)
        ).isInstanceOf(
                TokenOperations.InvalidTokenException.class
        );
    }

    @Test
    void refreshTokenIsValidImmediatelyBeforeExpiration() {

        String token = service.issueRefreshToken(
                USER_ID, 7L
        ).tokenValue();

        var verified = tokenOperations(
                NOW.plusSeconds(7200).minusNanos(1)
        ).verifyRefreshToken(token);

        assertThat(verified.userId()).isEqualTo(USER_ID);
    }

    @Test
    void refreshTokenExpiresExactlyAtTwoHours() {

        String token = service.issueRefreshToken(
                USER_ID, 7L
        ).tokenValue();

        assertThatThrownBy(() ->
                tokenOperations(NOW.plusSeconds(7200))
                        .verifyRefreshToken(token)
        ).isInstanceOf(
                TokenOperations.InvalidTokenException.class
        );

        assertThatThrownBy(() ->
                tokenOperations(NOW.plusSeconds(7201))
                        .verifyRefreshToken(token)
        ).isInstanceOf(
                TokenOperations.InvalidTokenException.class
        );
    }

    // Signature and algorithm validation

    @Test
    void rejectsTamperedAccessSignature() {

        String token = service.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        ).tokenValue();

        assertInvalidAccess(tamperSignature(token));
    }

    @Test
    void rejectsTamperedRefreshSignature() {

        String token = service.issueRefreshToken(
                USER_ID, 7L
        ).tokenValue();

        assertInvalidRefresh(tamperSignature(token));
    }

    @Test
    void rejectsAccessTokenSignedWithRefreshKey()
            throws Exception {

        assertInvalidAccess(
                signRefresh(accessClaims())
        );
    }

    @Test
    void rejectsRefreshTokenSignedWithAccessKey()
            throws Exception {

        assertInvalidRefresh(
                signAccess(refreshClaims())
        );
    }

    @Test
    void rejectsUnsupportedSigningAlgorithm()
            throws Exception {

        String key = encodedKey(48, 1);

        String access = sign(
                accessClaims(),
                key,
                JWSAlgorithm.HS384,
                JOSEObjectType.JWT
        );

        String refresh = sign(
                refreshClaims(),
                key,
                JWSAlgorithm.HS384,
                JOSEObjectType.JWT
        );

        assertInvalidAccess(access);
        assertInvalidRefresh(refresh);
    }

    @Test
    void rejectsUnsignedTokens()
            throws Exception {

        String access = new PlainJWT(
                JWTClaimsSet.parse(accessClaims())
        ).serialize();

        String refresh = new PlainJWT(
                JWTClaimsSet.parse(refreshClaims())
        ).serialize();

        assertInvalidAccess(access);
        assertInvalidRefresh(refresh);
    }

    @Test
    void rejectsUnexpectedJwtHeaderType()
            throws Exception {

        String token = sign(
                accessClaims(),
                ACCESS_KEY,
                JWSAlgorithm.HS256,
                new JOSEObjectType("unexpected")
        );

        assertInvalidAccess(token);
    }

    @Test
    void rejectsMissingJwtHeaderType()
            throws Exception {

        assertInvalidAccess(
                sign(
                        accessClaims(),
                        ACCESS_KEY,
                        JWSAlgorithm.HS256,
                        null
                )
        );

        assertInvalidRefresh(
                sign(
                        refreshClaims(),
                        REFRESH_KEY,
                        JWSAlgorithm.HS256,
                        null
                )
        );
    }

    // Malformed token inputs

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "not-a-token",
            "aaa.bbb",
            "aaa.bbb.ccc",
            "aaa.bbb.ccc.ddd",
            "aaa..ccc",
            "aaa.bbb.",
            "Bearer aaa.bbb.ccc",
            "a!a.bbb.ccc",
            "aaa.bbb.ccc\n"
    })
    void rejectsMalformedTokens(String token) {

        assertInvalidAccess(token);
        assertInvalidRefresh(token);
    }

    @Test
    void rejectsExcessivelyLargeToken() {

        String token = "a".repeat(4097);

        assertInvalidAccess(token);
        assertInvalidRefresh(token);
    }

    // Required access claims

    @ParameterizedTest
    @ValueSource(strings = {
            "iss",
            "aud",
            "sub",
            "iat",
            "exp",
            "token_use",
            "role"
    })
    void rejectsMissingAccessClaim(String claim)
            throws Exception {

        var claims = accessClaims();

        claims.remove(claim);

        assertInvalidAccess(
                signAccess(claims)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "iss",
            "aud",
            "sub",
            "iat",
            "exp",
            "token_use",
            "userId",
            "tokenId",
            "authRevision"
    })
    void rejectsMissingRefreshClaim(String claim)
            throws Exception {

        var claims = refreshClaims();

        claims.remove(claim);

        assertInvalidRefresh(
                signRefresh(claims)
        );
    }

    @Test
    void rejectsMalformedRefreshRevisions() throws Exception {
        for (Object revision : List.of(0, -1, "7", 7.0, 7.5, true,
                new java.math.BigInteger("9223372036854775808"))) {
            var claims = refreshClaims();
            claims.put("authRevision", revision);
            assertInvalidRefresh(signRefresh(claims));
        }
    }

    // Invalid shared claims

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSharedClaims")
    void rejectsInvalidSharedClaimsForBothTokenTypes(
            String description,
            String claim,
            Object value
    ) throws Exception {

        var access = accessClaims();

        access.put(claim, value);

        assertInvalidAccess(
                signAccess(access)
        );

        var refresh = refreshClaims();

        refresh.put(claim, value);

        assertInvalidRefresh(
                signRefresh(refresh)
        );
    }

    private static Stream<Arguments> invalidSharedClaims() {

        return Stream.of(
                Arguments.of(
                        "wrong issuer",
                        "iss",
                        "different-issuer"
                ),
                Arguments.of(
                        "non-string issuer",
                        "iss",
                        123
                ),
                Arguments.of(
                        "wrong audience",
                        "aud",
                        "other-audience"
                ),
                Arguments.of(
                        "empty audience array",
                        "aud",
                        List.of()
                ),
                Arguments.of(
                        "numeric audience",
                        "aud",
                        123
                ),
                Arguments.of(
                        "wrong purpose",
                        "token_use",
                        "unknown"
                ),
                Arguments.of(
                        "non-string purpose",
                        "token_use",
                        true
                ),
                Arguments.of(
                        "invalid UUID",
                        "sub",
                        "not-a-uuid"
                ),
                Arguments.of(
                        "abbreviated UUID",
                        "sub",
                        "1-1-1-1-1"
                ),
                Arguments.of(
                        "noncanonical UUID",
                        "sub",
                        USER_ID.toString().toUpperCase(
                                java.util.Locale.ROOT
                        )
                ),
                Arguments.of(
                        "nil UUID",
                        "sub",
                        "00000000-0000-0000-0000-000000000000"
                ),
                Arguments.of(
                        "numeric subject",
                        "sub",
                        123
                ),
                Arguments.of(
                        "null subject",
                        "sub",
                        null
                ),
                Arguments.of(
                        "string issued-at",
                        "iat",
                        Long.toString(NOW.getEpochSecond())
                ),
                Arguments.of(
                        "fractional issued-at",
                        "iat",
                        NOW.getEpochSecond() + 0.5
                ),
                Arguments.of(
                        "negative issued-at",
                        "iat",
                        -1L
                ),
                Arguments.of(
                        "future issued-at",
                        "iat",
                        NOW.plusSeconds(1).getEpochSecond()
                ),
                Arguments.of(
                        "string expiration",
                        "exp",
                        Long.toString(
                                NOW.plusSeconds(300)
                                        .getEpochSecond()
                        )
                ),
                Arguments.of(
                        "fractional expiration",
                        "exp",
                        NOW.getEpochSecond() + 300.5
                ),
                Arguments.of(
                        "overflowing expiration",
                        "exp",
                        Long.MAX_VALUE
                ),
                Arguments.of(
                        "null expiration",
                        "exp",
                        null
                )
        );
    }

    // Audience restrictions

    @Test
    void rejectsAdditionalAccessTokenAudience()
            throws Exception {

        var claims = accessClaims();

        claims.put(
                "aud",
                List.of(
                        "apexbank-api",
                        "other-api"
                )
        );

        assertInvalidAccess(signAccess(claims));
    }

    @Test
    void rejectsAdditionalRefreshTokenAudience()
            throws Exception {

        var claims = refreshClaims();

        claims.put(
                "aud",
                List.of(
                        "apexbank-session-renewal",
                        "apexbank-api"
                )
        );

        assertInvalidRefresh(signRefresh(claims));
    }

    // Business role restrictions

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "customer",
            "ROLE_CUSTOMER",
            "CUSTOMER ",
            " CUSTOMER",
            "SUPER_ADMIN",
            "CUSTOMER,ADMIN",
            "MANAGER ADMIN"
    })
    void rejectsInvalidAccessRole(String role)
            throws Exception {

        var claims = accessClaims();

        claims.put("role", role);

        assertInvalidAccess(
                signAccess(claims)
        );
    }

    @Test
    void rejectsRoleArrayAndNumericRole()
            throws Exception {

        var claims = accessClaims();

        claims.put(
                "role",
                List.of("CUSTOMER", "ADMIN")
        );

        assertInvalidAccess(signAccess(claims));

        claims.put("role", 1);

        assertInvalidAccess(signAccess(claims));

        claims.put("role", null);

        assertInvalidAccess(signAccess(claims));
    }

    // Refresh identity restrictions

    @Test
    void rejectsRefreshUserIdThatDiffersFromSubject()
            throws Exception {

        var claims = refreshClaims();

        claims.put(
                "userId",
                UUID.randomUUID().toString()
        );

        assertInvalidRefresh(
                signRefresh(claims)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "invalid-token-id",
            "1-1-1-1-1",
            "00000000-0000-0000-0000-000000000000",
            "123e4567-e89b-12d3-a456-426614174000",
            "550e8400-e29b-41d4-0716-446655440000",
            "550E8400-E29B-41D4-A716-446655440000"
    })
    void rejectsInvalidRefreshTokenIdentifier(String tokenId)
            throws Exception {

        var claims = refreshClaims();

        claims.put("tokenId", tokenId);

        assertInvalidRefresh(
                signRefresh(claims)
        );
    }

    @Test
    void rejectsNonStringRefreshIdentityClaims()
            throws Exception {

        var claims = refreshClaims();

        claims.put("userId", 123);

        assertInvalidRefresh(signRefresh(claims));

        claims = refreshClaims();

        claims.put("tokenId", List.of(TOKEN_ID.toString()));

        assertInvalidRefresh(signRefresh(claims));
    }

    // Exact lifetime restrictions

    @ParameterizedTest
    @ValueSource(longs = {
            -1L,
            0L,
            1L,
            299L,
            301L,
            7200L
    })
    void rejectsIncorrectAccessLifetime(long lifetime)
            throws Exception {

        var claims = accessClaims();

        claims.put(
                "exp",
                NOW.plusSeconds(lifetime).getEpochSecond()
        );

        assertInvalidAccess(
                signAccess(claims)
        );
    }

    @ParameterizedTest
    @ValueSource(longs = {
            -1L,
            0L,
            300L,
            7199L,
            7201L,
            86400L
    })
    void rejectsIncorrectRefreshLifetime(long lifetime)
            throws Exception {

        var claims = refreshClaims();

        claims.put(
                "exp",
                NOW.plusSeconds(lifetime).getEpochSecond()
        );

        assertInvalidRefresh(
                signRefresh(claims)
        );
    }

    @Test
    void rejectsFutureTokensWithOtherwiseCorrectLifetime()
            throws Exception {

        var access = accessClaims();

        setTimestamps(access, 1, 301);

        assertInvalidAccess(signAccess(access));

        var refresh = refreshClaims();

        setTimestamps(refresh, 1, 7201);

        assertInvalidRefresh(signRefresh(refresh));
    }

    // Token-purpose isolation

    @Test
    void refreshTokenCannotAuthenticateAsAccessToken() {

        String refresh = service.issueRefreshToken(
                USER_ID, 7L
        ).tokenValue();

        assertInvalidAccess(refresh);
    }

    @Test
    void accessTokenCannotBeUsedForRefresh() {

        String access = service.issueAccessToken(
                USER_ID,
                UserRole.ADMIN
        ).tokenValue();

        assertInvalidRefresh(access);
    }

    @Test
    void rejectsWrongPurposeEvenWithCorrectSigningKey()
            throws Exception {

        var access = accessClaims();

        access.put("token_use", "refresh");

        assertInvalidAccess(signAccess(access));

        var refresh = refreshClaims();

        refresh.put("token_use", "access");

        assertInvalidRefresh(signRefresh(refresh));
    }

    @Test
    void rejectsWrongAudienceEvenWithCorrectSigningKey()
            throws Exception {

        var access = accessClaims();

        access.put(
                "aud",
                "apexbank-session-renewal"
        );

        assertInvalidAccess(signAccess(access));

        var refresh = refreshClaims();

        refresh.put("aud", "apexbank-api");

        assertInvalidRefresh(signRefresh(refresh));
    }

    // Unexpected claims

    @ParameterizedTest
    @ValueSource(strings = {
            "email",
            "password",
            "passwordHash",
            "scope",
            "authorities",
            "tokenId",
            "userId",
            "nbf",
            "cnf"
    })
    void rejectsUnexpectedAccessClaim(String claim)
            throws Exception {

        var claims = accessClaims();

        claims.put(claim, "unexpected-value");

        assertInvalidAccess(
                signAccess(claims)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "role",
            "email",
            "password",
            "scope",
            "authorities",
            "nbf"
    })
    void rejectsUnexpectedRefreshClaim(String claim)
            throws Exception {

        var claims = refreshClaims();

        claims.put(claim, "unexpected-value");

        assertInvalidRefresh(
                signRefresh(claims)
        );
    }

    // Helpers

    private static void setTimestamps(
            Map<String, Object> claims,
            long issuedOffset,
            long expirationOffset
    ) {

        claims.put(
                "iat",
                NOW.plusSeconds(issuedOffset).getEpochSecond()
        );

        claims.put(
                "exp",
                NOW.plusSeconds(expirationOffset).getEpochSecond()
        );
    }

    private void assertInvalidAccess(String token) {

        assertThatThrownBy(() ->
                accessDecoder.decode(token)
        ).isInstanceOf(BadJwtException.class)
                .hasMessage("Invalid authentication token")
                .hasNoCause();
    }

    private void assertInvalidRefresh(String token) {

        assertThatThrownBy(() ->
                service.verifyRefreshToken(token)
        ).isInstanceOf(
                        TokenOperations.InvalidTokenException.class
                ).hasMessage("Invalid authentication token")
                .hasNoCause();
    }
}
