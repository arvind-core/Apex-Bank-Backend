package com.apexbank.modules.auth.infrastructure.security.jwt;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.SignedJWT;

import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.extension.ExtendWith;

import static com.apexbank.modules.auth.infrastructure.security.jwt.JwtTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JwtTokenServiceTest {

    private final TokenOperations service =
            tokenOperations(NOW);

    @Test
    void issuesManagerAccessForTheSpecifiedReenrollmentGeneration() {
        UUID generation = UUID.randomUUID();
        var issued = service.issueManagerAccessToken(USER_ID, generation);
        var decoded = accessDecoder(NOW).decode(issued.tokenValue());
        assertThat(decoded.getClaimAsString("managerAccessGeneration")).isEqualTo(generation.toString());
        assertThat(decoded.getClaimAsString("role")).isEqualTo("MANAGER");
        assertThat(decoded.getExpiresAt()).isEqualTo(NOW.plusSeconds(300));
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void issuesValidAccessTokenForEveryRole(UserRole role)
            throws Exception {

        TokenOperations.IssuedToken issued =
                service.issueAccessToken(USER_ID, role);

        SignedJWT signed = SignedJWT.parse(
                issued.tokenValue()
        );

        assertThat(signed.getHeader().getAlgorithm())
                .isEqualTo(JWSAlgorithm.HS256);

        assertThat(signed.getHeader().getType())
                .isEqualTo(JOSEObjectType.JWT);

        assertThat(signed.verify(
                new MACVerifier(
                        Base64.getDecoder().decode(ACCESS_KEY)
                )
        )).isTrue();

        assertThat(signed.verify(
                new MACVerifier(
                        Base64.getDecoder().decode(REFRESH_KEY)
                )
        )).isFalse();

        var claims = signed.getJWTClaimsSet();

        assertThat(claims.getClaims())
                .containsOnlyKeys(
                        "iss",
                        "aud",
                        "sub",
                        "iat",
                        "exp",
                        "token_use",
                        "role"
                );

        assertThat(claims.getIssuer())
                .isEqualTo("apexbank");

        assertThat(claims.getAudience())
                .containsExactly("apexbank-api");

        assertThat(claims.getSubject())
                .isEqualTo(USER_ID.toString());

        assertThat(claims.getStringClaim("role"))
                .isEqualTo(role.name());

        assertThat(claims.getStringClaim("token_use"))
                .isEqualTo("access");

        assertThat(claims.getIssueTime().toInstant())
                .isEqualTo(NOW);

        assertThat(claims.getExpirationTime().toInstant())
                .isEqualTo(NOW.plusSeconds(300));

        assertThat(issued.expiresAt())
                .isEqualTo(NOW.plusSeconds(300));

        Jwt verified = accessDecoder(NOW)
                .decode(issued.tokenValue());

        assertThat(verified.getSubject())
                .isEqualTo(USER_ID.toString());

        assertThat(verified.getClaimAsString("role"))
                .isEqualTo(role.name());

        assertThat(Duration.between(
                verified.getIssuedAt(),
                verified.getExpiresAt()
        )).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void issuesValidRefreshTokenWithoutRole()
            throws Exception {

        TokenOperations.IssuedToken issued =
                service.issueRefreshToken(USER_ID, 7L);

        SignedJWT signed = SignedJWT.parse(
                issued.tokenValue()
        );

        assertThat(signed.getHeader().getAlgorithm())
                .isEqualTo(JWSAlgorithm.HS256);

        assertThat(signed.getHeader().getType())
                .isEqualTo(JOSEObjectType.JWT);

        assertThat(signed.verify(
                new MACVerifier(
                        Base64.getDecoder().decode(REFRESH_KEY)
                )
        )).isTrue();

        assertThat(signed.verify(
                new MACVerifier(
                        Base64.getDecoder().decode(ACCESS_KEY)
                )
        )).isFalse();

        var claims = signed.getJWTClaimsSet();

        assertThat(claims.getClaims())
                .containsOnlyKeys(
                        "iss",
                        "aud",
                        "sub",
                        "iat",
                        "exp",
                        "token_use",
                        "userId",
                        "tokenId",
                        "authRevision"
                );

        assertThat(claims.getIssuer())
                .isEqualTo("apexbank");

        assertThat(claims.getAudience())
                .containsExactly(
                        "apexbank-session-renewal"
                );

        assertThat(claims.getSubject())
                .isEqualTo(USER_ID.toString());

        assertThat(claims.getStringClaim("userId"))
                .isEqualTo(USER_ID.toString());

        assertThat(claims.getStringClaim("token_use"))
                .isEqualTo("refresh");

        assertThat(claims.getIssueTime().toInstant())
                .isEqualTo(NOW);

        assertThat(claims.getExpirationTime().toInstant())
                .isEqualTo(NOW.plusSeconds(7200));

        assertThat(issued.expiresAt())
                .isEqualTo(NOW.plusSeconds(7200));

        UUID tokenId = UUID.fromString(
                claims.getStringClaim("tokenId")
        );

        assertThat(tokenId.version()).isEqualTo(4);
        assertThat(tokenId.variant()).isEqualTo(2);

        TokenOperations.VerifiedRefreshToken verified =
                service.verifyRefreshToken(
                        issued.tokenValue()
                );

        assertThat(verified.userId())
                .isEqualTo(USER_ID);

        assertThat(verified.tokenId())
                .isEqualTo(tokenId);

        assertThat(verified.issuedAt())
                .isEqualTo(NOW);

        assertThat(verified.expiresAt())
                .isEqualTo(NOW.plusSeconds(7200));

        assertThat(Duration.between(
                verified.issuedAt(),
                verified.expiresAt()
        )).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void refreshTokenIdentifiersAreUniqueDuringConcurrentIssuance() {

        var identifiers = IntStream.range(0, 256)
                .parallel()
                .mapToObj(ignored -> {

                    var issued =
                            service.issueRefreshToken(USER_ID, 7L);

                    return service.verifyRefreshToken(
                            issued.tokenValue()
                    ).tokenId();
                })
                .toList();

        assertThat(identifiers)
                .hasSize(256)
                .doesNotHaveDuplicates()
                .allSatisfy(identifier -> {

                    assertThat(identifier.version())
                            .isEqualTo(4);

                    assertThat(identifier.variant())
                            .isEqualTo(2);
                });
    }

    @Test
    void issuanceUsesInjectedClockAndWholeSeconds() {

        TokenOperations subsecondService =
                tokenOperations(NOW.plusMillis(987));

        var access = subsecondService.issueAccessToken(
                USER_ID,
                UserRole.CUSTOMER
        );

        var refresh =
                subsecondService.issueRefreshToken(USER_ID, 7L);

        Jwt verifiedAccess =
                accessDecoder(NOW.plusMillis(987))
                        .decode(access.tokenValue());

        var verifiedRefresh =
                subsecondService.verifyRefreshToken(
                        refresh.tokenValue()
                );

        assertThat(verifiedAccess.getIssuedAt())
                .isEqualTo(NOW);

        assertThat(verifiedRefresh.issuedAt())
                .isEqualTo(NOW);

        assertThat(access.expiresAt())
                .isEqualTo(NOW.plusSeconds(300));

        assertThat(refresh.expiresAt())
                .isEqualTo(NOW.plusSeconds(7200));
    }

    @Test
    void rejectsMissingUserIdentityDuringIssuance() {

        assertThatThrownBy(() ->
                service.issueAccessToken(
                        null,
                        UserRole.CUSTOMER
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                service.issueRefreshToken(null, 7L)
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNilUserIdentityDuringIssuance() {

        UUID nil = new UUID(0L, 0L);

        assertThatThrownBy(() ->
                service.issueAccessToken(
                        nil,
                        UserRole.CUSTOMER
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                service.issueRefreshToken(nil, 7L)
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingRoleDuringAccessTokenIssuance() {

        assertThatThrownBy(() ->
                service.issueAccessToken(USER_ID, null)
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("User role is required");
    }

    @Test
    void issuedAndVerifiedTokenRepresentationsAreRedacted() {

        var access = service.issueAccessToken(
                USER_ID,
                UserRole.ADMIN
        );

        var refresh =
                service.issueRefreshToken(USER_ID, 7L);

        var verified = service.verifyRefreshToken(
                refresh.tokenValue()
        );

        assertThat(access.toString())
                .contains("REDACTED")
                .doesNotContain(access.tokenValue());

        assertThat(refresh.toString())
                .contains("REDACTED")
                .doesNotContain(refresh.tokenValue());

        assertThat(verified.toString())
                .contains("REDACTED")
                .doesNotContain(
                        USER_ID.toString(),
                        verified.tokenId().toString(),
                        refresh.tokenValue()
                );
    }

    @ParameterizedTest
    @EnumSource(JwtTokenType.class)
    @ExtendWith(OutputCaptureExtension.class)
    void encoderFailuresDoNotExposeSensitiveInformation(
            JwtTokenType tokenType,
            CapturedOutput output
    ) {

        TokenOperations isolatedService =
                tokenOperations(NOW);

        JwtEncoder failingEncoder =
                mock(JwtEncoder.class);

        String sensitiveDiagnostic =
                "synthetic-encoder-secret "
                        + ACCESS_KEY
                        + " "
                        + REFRESH_KEY
                        + " "
                        + USER_ID;

        when(failingEncoder.encode(
                any(JwtEncoderParameters.class)
        )).thenThrow(
                new JwtEncodingException(
                        sensitiveDiagnostic
                )
        );

        String encoderField = switch (tokenType) {
            case ACCESS -> "accessEncoder";
            case REFRESH -> "refreshEncoder";
        };

        ReflectionTestUtils.setField(
                isolatedService,
                encoderField,
                failingEncoder
        );

        assertThatThrownBy(() -> {

            switch (tokenType) {

                case ACCESS ->
                        isolatedService.issueAccessToken(
                                USER_ID,
                                UserRole.ADMIN
                        );

                case REFRESH ->
                        isolatedService.issueRefreshToken(
                                USER_ID, 7L
                        );
            }

        }).isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT issuance failed")
                .hasNoCause();

        verify(failingEncoder).encode(
                any(JwtEncoderParameters.class)
        );

        assertThat(output.getAll())
                .contains(
                        "JWT_ISSUANCE_FAILED",
                        "JWT_ISSUANCE",
                        "FAILED",
                        tokenType.name()
                )
                .doesNotContain(
                        "synthetic-encoder-secret",
                        sensitiveDiagnostic,
                        ACCESS_KEY,
                        REFRESH_KEY,
                        USER_ID.toString()
                );
    }
}
