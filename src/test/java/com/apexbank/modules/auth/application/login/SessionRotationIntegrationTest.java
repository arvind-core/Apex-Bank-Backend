package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.modules.auth.application.session.SessionSecurityStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;

class SessionRotationIntegrationTest extends LoginCompletionFixture {
    @DynamicPropertySource
    static void configureSession(DynamicPropertyRegistry properties) {
        properties.add("apexbank.auth.session.enabled", () -> true);
        properties.add("apexbank.auth.session.rate-limit.hmac-key",
                () -> "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0c=");
        properties.add("apexbank.auth.session.rate-limit.max-requests", () -> 8);
        properties.add("apexbank.auth.session.rate-limit.window", () -> "1m");
    }

    @Autowired SessionService sessions;
    @Autowired StringRedisTemplate redis;
    @Autowired JwtDecoder accessDecoder;
    @MockitoSpyBean TokenOperations tokens;
    @MockitoSpyBean SessionSecurityStore store;

    @Test
    void concurrentRotationReturnsExactlyOneReplacementAndAReplayCannotRecoverIt() throws Exception {
        clock.advance(-Duration.ofHours(1).toSeconds());
        var started = start(UserRole.CUSTOMER);
        var login = complete(started);
        clock.advance(Duration.ofHours(1).toSeconds());
        var firstToken = tokens.verifyRefreshToken(login.refreshToken());
        assertThat(firstToken.authRevision()).isEqualTo(account(started).getAuthRevision());
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> rotate = () -> {
            ready.countDown();
            await(start);
            try {
                var renewed = sessions.rotate(login.refreshToken(), null, ip());
                var issued = tokens.verifyRefreshToken(renewed.refreshToken());
                assertThat(accessDecoder.decode(renewed.accessToken()).getClaimAsString("role"))
                        .isEqualTo(UserRole.CUSTOMER.name());
                assertThat(issued.userId()).isEqualTo(started.owner().id());
                assertThat(issued.tokenId()).isNotEqualTo(firstToken.tokenId());
                assertThat(issued.authRevision()).isEqualTo(firstToken.authRevision());
                return true;
            } catch (ApexBankException rejected) {
                assertThat(rejected.getErrorCode()).isEqualTo("INVALID_REFRESH_TOKEN");
                return false;
            }
        };
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(rotate);
            var second = threads.submit(rotate);
            await(ready);
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }

        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(login.refreshToken(), null, ip()));
        String stateKey = "apexbank:auth:session:v1:token:" + firstToken.tokenId();
        assertThat(redis.opsForValue().get(stateKey)).isEqualTo("used");
        assertThat(redis.getExpire(stateKey, TimeUnit.MILLISECONDS))
                .isBetween(Duration.ofMinutes(59).toMillis(), Duration.ofHours(1).toMillis());
    }

    @Test
    void revocationIsIdempotentAndBoundToThePresentedIdentity() {
        var started = start(UserRole.CUSTOMER);
        String refresh = complete(started).refreshToken();
        UUID stranger = UUID.randomUUID();
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.revoke(refresh, stranger, ip()));
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(refresh, stranger, ip()));
        sessions.revoke(refresh, started.owner().id(), ip());
        sessions.revoke(refresh, null, ip());
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(refresh, null, ip()));
    }

    @Test
    void revisionChangesAndDeactivationRejectEarlierCredentials() {
        var started = start(UserRole.CUSTOMER);
        String stale = complete(started).refreshToken();
        UUID owner = started.owner().id();
        jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                .param("id", owner).param("hash", encoder.encode("New synthetic password fixture 10!")).update();
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(stale, null, ip()));

        String current = tokens.issueRefreshToken(owner, account(started).getAuthRevision()).tokenValue();
        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", owner).update();
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(current, null, ip()));
    }

    @Test
    void expiryAndSigningFailureNeverReturnReplacementCredentials() {
        var started = start(UserRole.CUSTOMER);
        String old = complete(started).refreshToken();
        clock.advance(Duration.ofHours(2).toSeconds());
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(old, null, ip()));
        String current = tokens.issueRefreshToken(started.owner().id(), account(started).getAuthRevision())
                .tokenValue();
        doThrow(new IllegalStateException("Synthetic signing failure")).when(tokens)
                .issueRefreshToken(eq(started.owner().id()), anyLong());
        assertError("SESSION_UNAVAILABLE", () -> sessions.rotate(current, null, ip()));
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(current, null, ip()));
    }

    @Test
    void redisFailureBlocksRefreshAndRevocationWithoutIssuingCredentials() throws Exception {
        var started = start(UserRole.CUSTOMER);
        String refresh = complete(started).refreshToken();
        try {
            var pause = redisContainer.execInContainer("redis-cli", "CLIENT", "PAUSE", "6000", "ALL");
            assertThat(pause.getStdout().trim()).isEqualTo("OK");
            assertError("SESSION_UNAVAILABLE", () -> sessions.rotate(refresh, null, ip()));
            assertError("SESSION_UNAVAILABLE", () -> sessions.revoke(refresh, null, ip()));
        } finally {
            assertThat(redisContainer.execInContainer("redis-cli", "CLIENT", "UNPAUSE").getExitCode()).isZero();
        }
        assertThat(sessions.rotate(refresh, null, ip())).isNotNull();
    }

    @Test
    void rotationWithAnAmbiguousRedisResponseCannotBeReplayed() {
        var started = start(UserRole.CUSTOMER);
        String refresh = complete(started).refreshToken();
        var presented = tokens.verifyRefreshToken(refresh);
        doAnswer(invocation -> {
            assertOutsideTransaction();
            assertThat((Boolean) invocation.callRealMethod()).isTrue();
            throw new ApexBankException("SESSION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Session functionality is temporarily unavailable.");
        }).doCallRealMethod().when(store).claimRotation(presented.tokenId(), presented.expiresAt());

        assertError("SESSION_UNAVAILABLE", () -> sessions.rotate(refresh, null, ip()));
        assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate(refresh, null, ip()));
    }

    @Test
    void invalidCredentialsStillConsumeDistributedAbuseQuota() {
        String address = ip();
        for (int attempt = 0; attempt < 8; attempt++) {
            assertError("INVALID_REFRESH_TOKEN", () -> sessions.rotate("invalid", null, address));
        }
        assertError("RATE_LIMIT_EXCEEDED", () -> sessions.revoke("invalid", null, address));
    }
}
