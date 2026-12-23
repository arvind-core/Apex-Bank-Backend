package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;

@Slf4j
final class JwtTokenService implements TokenOperations {

    private static final JwsHeader SIGNING_HEADER =
            JwsHeader.with(MacAlgorithm.HS256)
                    .type("JWT")
                    .build();

    private final JwtEncoder accessEncoder;
    private final JwtEncoder refreshEncoder;
    private final JwtDecoder refreshDecoder;
    private final JwtDecoder logoutDecoder;
    private final Clock clock;

    JwtTokenService(
            JwtEncoder accessEncoder,
            JwtEncoder refreshEncoder,
            JwtDecoder refreshDecoder,
            JwtDecoder logoutDecoder,
            Clock clock
    ) {
        this.accessEncoder = accessEncoder;
        this.refreshEncoder = refreshEncoder;
        this.refreshDecoder = refreshDecoder;
        this.logoutDecoder = logoutDecoder;
        this.clock = clock;
    }

    @Override
    public IssuedToken issueAccessToken(
            UUID userId,
            UserRole role
    ) {
        return issueAccessToken(userId, role, null, null);
    }

    @Override
    public IssuedToken issueManagerAccessToken(UUID userId, UUID generation) {
        return issueAccessToken(userId, UserRole.MANAGER, Objects.requireNonNull(generation), null);
    }

    @Override
    public IssuedToken issueCustomerSessionAccessToken(UUID userId, String refreshToken) {
        var session = verifyRefreshToken(refreshToken);
        if (!userId.equals(session.userId())) {
            throw new InvalidTokenException();
        }
        return issueAccessToken(userId, UserRole.CUSTOMER, null, session);
    }

    private IssuedToken issueAccessToken(UUID userId, UserRole role, UUID generation, VerifiedRefreshToken session) {

        requireUserId(userId);

        Objects.requireNonNull(
                role,
                "User role is required"
        );

        Instant issuedAt = issuanceTime();

        var claims = baseClaims(
                userId,
                issuedAt,
                JwtTokenType.ACCESS
        )
                .claim("role", role.name());
        if (generation != null) {
            claims.claim(JwtTokenType.MANAGER_ACCESS_GENERATION, generation.toString());
        }

        if (session != null) {
            claims.claim("authRevision", session.authRevision())
                    .claim("customerSessionId", session.tokenId().toString());
        }

        return encode(
                accessEncoder,
                claims.build(),
                JwtTokenType.ACCESS
        );
    }

    @Override
    public IssuedToken issueRefreshToken(
            UUID userId,
            long authRevision
    ) {

        requireUserId(userId);

        if (authRevision <= 0) {
            throw new IllegalArgumentException("Positive authentication revision is required");
        }

        Instant issuedAt = issuanceTime();

        JwtClaimsSet claims = baseClaims(
                userId,
                issuedAt,
                JwtTokenType.REFRESH
        )
                .claim("userId", userId.toString())
                .claim("tokenId", UUID.randomUUID().toString())
                .claim("authRevision", authRevision)
                .build();

        return encode(
                refreshEncoder,
                claims,
                JwtTokenType.REFRESH
        );
    }

    @Override
    public VerifiedRefreshToken verifyRefreshToken(String token) {
        return verifyRefreshToken(token, refreshDecoder);
    }

    @Override
    public VerifiedRefreshToken verifyRefreshTokenForLogout(String token) {
        return verifyRefreshToken(token, logoutDecoder);
    }

    private static VerifiedRefreshToken verifyRefreshToken(String token, JwtDecoder decoder) {
        try {
            Jwt jwt = decoder.decode(token);

            return new VerifiedRefreshToken(
                    UUID.fromString(jwt.getSubject()),
                    UUID.fromString(
                            jwt.getClaimAsString("tokenId")
                    ),
                    JwtTokenValidator.authenticationRevision(jwt.getClaims().get("authRevision")),
                    jwt.getIssuedAt(),
                    jwt.getExpiresAt()
            );

        } catch (JwtException | IllegalArgumentException exception) {

            throw new InvalidTokenException();
        }
    }

    private static JwtClaimsSet.Builder baseClaims(
            UUID userId,
            Instant issuedAt,
            JwtTokenType tokenType
    ) {

        return JwtClaimsSet.builder()
                .issuer(JwtTokenType.ISSUER)
                .audience(List.of(tokenType.audience()))
                .subject(userId.toString())
                .issuedAt(issuedAt)
                .expiresAt(
                        issuedAt.plus(tokenType.lifetime())
                )
                .claim("token_use", tokenType.purpose());
    }

    private static IssuedToken encode(
            JwtEncoder encoder,
            JwtClaimsSet claims,
            JwtTokenType tokenType
    ) {

        try {

            Jwt jwt = encoder.encode(
                    JwtEncoderParameters.from(
                            SIGNING_HEADER,
                            claims
                    )
            );

            return new IssuedToken(
                    jwt.getTokenValue(),
                    jwt.getExpiresAt()
            );

        } catch (JwtException exception) {

            log.atError()
                    .addKeyValue(
                            "event",
                            "JWT_ISSUANCE_FAILED"
                    )
                    .addKeyValue(
                            "operation",
                            "JWT_ISSUANCE"
                    )
                    .addKeyValue(
                            "outcome",
                            "FAILED"
                    )
                    .addKeyValue(
                            "tokenType",
                            tokenType.name()
                    )
                    .log("JWT issuance failed");

            throw new IllegalStateException(
                    "JWT issuance failed"
            );
        }
    }

    private Instant issuanceTime() {

        return clock.instant()
                .truncatedTo(ChronoUnit.SECONDS);
    }

    private static void requireUserId(UUID userId) {

        if (!JwtTokenValidator.isValidUserId(userId)) {
            throw new IllegalArgumentException(
                    "Valid user account ID is required"
            );
        }
    }
}
