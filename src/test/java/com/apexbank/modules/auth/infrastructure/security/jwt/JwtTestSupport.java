package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.oauth2.jwt.JwtDecoder;

final class JwtTestSupport {

    static final Instant NOW =
            Instant.parse("2026-01-01T12:00:00Z");

    static final UUID USER_ID = UUID.fromString(
            "123e4567-e89b-12d3-a456-426614174000"
    );

    static final UUID TOKEN_ID = UUID.fromString(
            "550e8400-e29b-41d4-a716-446655440000"
    );

    // Deterministic fixtures exclusively for automated tests.
    static final String ACCESS_KEY = encodedKey(32, 1);
    static final String REFRESH_KEY = encodedKey(32, 65);

    private JwtTestSupport() {
    }

    static Clock clock(Instant instant) {

        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    static String encodedKey(int length, int offset) {

        byte[] bytes = new byte[length];

        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) (i + offset);
        }

        return Base64.getEncoder()
                .encodeToString(bytes);
    }

    static JwtSigningKeys signingKeys() {

        return new JwtCryptoConfig().jwtSigningKeys(
                new JwtCryptoProperties(
                        true,
                        ACCESS_KEY,
                        REFRESH_KEY
                )
        );
    }

    static TokenOperations tokenOperations(Instant instant) {

        return new JwtCryptoConfig().tokenOperations(
                signingKeys(),
                clock(instant)
        );
    }

    static JwtDecoder accessDecoder(Instant instant) {

        return new JwtCryptoConfig().accessJwtDecoder(
                signingKeys(),
                clock(instant)
        );
    }

    static Map<String, Object> accessClaims() {

        Map<String, Object> claims = new LinkedHashMap<>();

        claims.put("iss", "apexbank");
        claims.put("aud", "apexbank-api");
        claims.put("sub", USER_ID.toString());
        claims.put("iat", NOW.getEpochSecond());
        claims.put("exp", NOW.plusSeconds(300).getEpochSecond());
        claims.put("token_use", "access");
        claims.put("role", "CUSTOMER");

        return claims;
    }

    static Map<String, Object> refreshClaims() {

        Map<String, Object> claims = new LinkedHashMap<>();

        claims.put("iss", "apexbank");
        claims.put("aud", "apexbank-session-renewal");
        claims.put("sub", USER_ID.toString());
        claims.put("iat", NOW.getEpochSecond());
        claims.put("exp", NOW.plusSeconds(7200).getEpochSecond());
        claims.put("token_use", "refresh");
        claims.put("userId", USER_ID.toString());
        claims.put("tokenId", TOKEN_ID.toString());
        claims.put("authRevision", 7L);

        return claims;
    }

    static String signAccess(Map<String, Object> claims)
            throws JOSEException {

        return sign(
                claims,
                ACCESS_KEY,
                JWSAlgorithm.HS256,
                JOSEObjectType.JWT
        );
    }

    static String signRefresh(Map<String, Object> claims)
            throws JOSEException {

        return sign(
                claims,
                REFRESH_KEY,
                JWSAlgorithm.HS256,
                JOSEObjectType.JWT
        );
    }

    static String sign(
            Map<String, Object> claims,
            String encodedKey,
            JWSAlgorithm algorithm,
            JOSEObjectType type
    ) throws JOSEException {

        JWSHeader.Builder header =
                new JWSHeader.Builder(algorithm);

        if (type != null) {
            header.type(type);
        }

        JWSObject jws = new JWSObject(
                header.build(),
                new Payload(claims)
        );

        jws.sign(
                new MACSigner(
                        Base64.getDecoder().decode(encodedKey)
                )
        );

        return jws.serialize();
    }

    static String tamperSignature(String token) {

        int signatureStart = token.lastIndexOf('.') + 1;

        char original = token.charAt(signatureStart);
        char replacement = original == 'A' ? 'B' : 'A';

        return token.substring(0, signatureStart)
                + replacement
                + token.substring(signatureStart + 1);
    }
}
