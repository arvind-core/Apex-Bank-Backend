package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;
import java.time.Clock;
import javax.crypto.SecretKey;
import java.util.List;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.jwt",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
@EnableConfigurationProperties(JwtCryptoProperties.class)
class JwtCryptoConfig {

    private static final int SIGNING_KEY_LENGTH_BYTES = 32;

    private static final String SIGNING_KEY_ALGORITHM =
            "HmacSHA256";

    private static final int MAX_TOKEN_LENGTH = 4096;

    @Bean
    JwtSigningKeys jwtSigningKeys(
            JwtCryptoProperties properties
    ) {

        byte[] accessKey = null;
        byte[] refreshKey = null;

        try {
            accessKey = decodeSigningKey(
                    properties.accessSigningKey(),
                    "Access"
            );

            refreshKey = decodeSigningKey(
                    properties.refreshSigningKey(),
                    "Refresh"
            );

            if (MessageDigest.isEqual(accessKey, refreshKey)) {
                throw new IllegalArgumentException(
                        "JWT signing keys must be different"
                );
            }

            return new JwtSigningKeys(
                    new SecretKeySpec(
                            accessKey,
                            SIGNING_KEY_ALGORITHM
                    ),
                    new SecretKeySpec(
                            refreshKey,
                            SIGNING_KEY_ALGORITHM
                    )
            );

        } finally {

            if (accessKey != null) {
                Arrays.fill(accessKey, (byte) 0);
            }

            if (refreshKey != null) {
                Arrays.fill(refreshKey, (byte) 0);
            }
        }
    }

    @Bean
    JwtDecoder accessJwtDecoder(
            JwtSigningKeys signingKeys,
            Clock clock
    ) {

        return createDecoder(
                signingKeys.accessKey(),
                JwtTokenType.ACCESS,
                clock,
                false
        );
    }

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {

        JwtAuthenticationConverter converter =
                new JwtAuthenticationConverter();

        converter.setJwtGrantedAuthoritiesConverter(
                jwt -> List.of()
        );

        converter.setJwtPrincipalConverter(
                jwt -> {
                    String generation = jwt.getClaimAsString(JwtTokenType.MANAGER_ACCESS_GENERATION);
                    String session = jwt.getClaimAsString("customerSessionId");
                    return new JwtAuthenticatedIdentity(
                        UUID.fromString(jwt.getSubject()),
                        UserRole.valueOf(
                                jwt.getClaimAsString("role")
                        ), generation == null ? null : UUID.fromString(generation),
                            session == null ? 0 : JwtTokenValidator.authenticationRevision(jwt.getClaims().get("authRevision")),
                            session == null ? null : UUID.fromString(session), jwt.getExpiresAt());
                }
        );

        return converter;
    }

    @Bean
    TokenOperations tokenOperations(
            JwtSigningKeys signingKeys,
            Clock clock
    ) {

        NimbusJwtEncoder accessEncoder =
                NimbusJwtEncoder
                        .withSecretKey(signingKeys.accessKey())
                        .algorithm(MacAlgorithm.HS256)
                        .build();

        NimbusJwtEncoder refreshEncoder =
                NimbusJwtEncoder
                        .withSecretKey(signingKeys.refreshKey())
                        .algorithm(MacAlgorithm.HS256)
                        .build();

        JwtDecoder refreshDecoder = createDecoder(
                signingKeys.refreshKey(),
                JwtTokenType.REFRESH,
                clock,
                false
        );

        JwtDecoder logoutDecoder = createDecoder(signingKeys.refreshKey(), JwtTokenType.REFRESH, clock, true);

        return new JwtTokenService(
                accessEncoder,
                refreshEncoder,
                refreshDecoder,
                logoutDecoder,
                clock
        );
    }

    private static JwtDecoder createDecoder(
            SecretKey signingKey,
            JwtTokenType tokenType,
            Clock clock,
            boolean allowExpired
    ) {

        NimbusJwtDecoder decoder =
                NimbusJwtDecoder
                        .withSecretKey(signingKey)
                        .macAlgorithm(MacAlgorithm.HS256)
                        .build();

        decoder.setJwtValidator(
                new JwtTokenValidator(
                        tokenType,
                        clock,
                        allowExpired
                )
        );

        return token -> {

            if (token == null
                    || token.isBlank()
                    || token.length() > MAX_TOKEN_LENGTH) {

                throw invalidToken(tokenType);
            }

            try {

                return decoder.decode(token);

            } catch (JwtException
                     | IllegalArgumentException exception) {

                throw invalidToken(tokenType);
            }
        };
    }

    private static BadJwtException invalidToken(
            JwtTokenType tokenType
    ) {

        log.atWarn()
                .addKeyValue(
                        "event",
                        "JWT_VALIDATION_FAILED"
                )
                .addKeyValue(
                        "operation",
                        "JWT_VALIDATION"
                )
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue(
                        "tokenType",
                        tokenType.name()
                )
                .addKeyValue(
                        "reason",
                        "INVALID_TOKEN"
                )
                .log("JWT validation failed");

        return new BadJwtException(
                "Invalid authentication token"
        );
    }

    private static byte[] decodeSigningKey(
            String encodedKey,
            String purpose
    ) {

        if (encodedKey == null || encodedKey.isBlank()) {
            throw invalidSigningKey(purpose);
        }

        byte[] decodedKey;

        try {
            decodedKey = Base64.getDecoder().decode(encodedKey);

        } catch (IllegalArgumentException exception) {
            throw invalidSigningKey(purpose);
        }

        if (decodedKey.length != SIGNING_KEY_LENGTH_BYTES
                || !Base64.getEncoder()
                .encodeToString(decodedKey)
                .equals(encodedKey)) {

            Arrays.fill(decodedKey, (byte) 0);

            throw invalidSigningKey(purpose);
        }

        return decodedKey;
    }

    private static IllegalArgumentException invalidSigningKey(
            String purpose
    ) {

        return new IllegalArgumentException(
                purpose
                        + " JWT signing key must contain exactly "
                        + "32 bytes encoded as standard padded Base64"
        );
    }
}
