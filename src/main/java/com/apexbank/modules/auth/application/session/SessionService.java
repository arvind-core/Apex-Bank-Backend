package com.apexbank.modules.auth.application.session;

import com.apexbank.modules.auth.application.identity.IdentityEligibilityService;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.application.token.TokenOperations.VerifiedRefreshToken;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.core.env.Environment;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(com.apexbank.shared.security.AuthHttpActivation.SupportedProfile.class)
@ConditionalOnProperty(name = {"apexbank.auth.jwt.enabled", "apexbank.auth.session.enabled"}, havingValue = "true")
public class SessionService {
    private final TokenOperations tokens;
    private final SessionSecurityStore store;
    private final UserAccountRepository accounts;
    private final IdentityEligibilityService eligibility;
    private final ManagerReactivationStore reactivation;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final boolean cardRevealEnabled;
    private final boolean bindCustomerSession;

    SessionService(TokenOperations tokens, SessionSecurityStore store, UserAccountRepository accounts,
                   IdentityEligibilityService eligibility, ManagerReactivationStore reactivation, Clock clock,
                   PlatformTransactionManager transactionManager, Environment environment) {
        this.tokens = tokens;
        this.store = store;
        this.accounts = accounts;
        this.eligibility = eligibility;
        this.reactivation = reactivation;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.bindCustomerSession = AuthHttpActivation.bindCustomerSession(environment);
        this.cardRevealEnabled = AuthHttpActivation.cardNumberReveal(environment) || AuthHttpActivation.cardCvvReveal(environment);
    }

    public Rotation rotate(String credential, UUID expectedUserId, String trustedClientIp) {
        return rotate(credential, expectedUserId, trustedClientIp, role -> true, false);
    }

    public Rotation rotateCustomer(String credential, UUID expectedUserId, String trustedClientIp) {
        return rotate(credential, expectedUserId, trustedClientIp, role -> role == UserRole.CUSTOMER, true);
    }

    public Rotation rotateEmployee(String credential, UUID expectedUserId, String trustedClientIp) {
        return rotate(credential, expectedUserId, trustedClientIp, UserRole::isEmployee, true);
    }

    private Rotation rotate(String credential, UUID expectedUserId, String trustedClientIp,
                            Predicate<UserRole> allowedRole, boolean scoped) {
        requireStandaloneExecution();
        store.admit(trustedClientIp);
        var presented = verify(credential, expectedUserId, tokens::verifyRefreshToken);
        Rotation rotation;
        try {
            if (scoped && !hasRole(presented.userId(), allowedRole)) {
                throw rejected();
            }
            if (!cardRevealEnabled && !store.claimRotation(presented.tokenId(), presented.expiresAt())) {
                throw rejected();
            }
            rotation = Objects.requireNonNull(transaction.execute(status -> issue(presented, allowedRole)));
        } catch (ApexBankException rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "SESSION_ROTATION_UNAVAILABLE")
                    .addKeyValue("outcome", "FAILED").log("Session renewal temporarily unavailable");
            throw unavailable();
        }
        log.atInfo().addKeyValue("event", "SESSION_ROTATED")
                .addKeyValue("outcome", "SUCCEEDED").log("Session renewal completed");
        return rotation;
    }

    public void revoke(String credential, UUID expectedUserId, String trustedClientIp) {
        revoke(credential, expectedUserId, trustedClientIp, false);
    }

    public void revokeEmployee(String credential, UUID expectedUserId, String trustedClientIp) {
        revoke(credential, expectedUserId, trustedClientIp, true);
    }

    private void revoke(String credential, UUID expectedUserId, String trustedClientIp, boolean employee) {
        requireStandaloneExecution();
        store.admit(trustedClientIp);
        if (credential == null) {
            return;
        }
        var presented = verify(credential, expectedUserId, tokens::verifyRefreshTokenForLogout);
        boolean expired = !presented.expiresAt().isAfter(clock.instant());
        if (employee) {
            requireEmployeeLogout(presented, expired);
        }
        if (expired) {
            return;
        }
        if (cardRevealEnabled && !employee) {
            transaction.executeWithoutResult(status -> {
                accounts.findByIdForUpdate(presented.userId());
                revokePresented(presented);
            });
        } else {
            revokePresented(presented);
        }
        log.atInfo().addKeyValue("event", "SESSION_REVOKED")
                .addKeyValue("outcome", "SUCCEEDED").log("Presented session credential is blocked");
    }

    private void revokePresented(VerifiedRefreshToken presented) {
        if (!store.revoke(presented.tokenId(), presented.expiresAt())) {
            throw rejected();
        }
    }

    private boolean hasRole(UUID userId, Predicate<UserRole> allowedRole) {
        return accounts.findById(userId).map(account -> allowedRole.test(account.getRole())).orElse(false);
    }

    private void requireEmployeeLogout(VerifiedRefreshToken token, boolean expired) {
        try {
            transaction.executeWithoutResult(status -> {
                var account = accounts.findByIdForUpdate(token.userId()).orElseThrow(SessionService::rejected);
                if (!account.getRole().isEmployee() || (!expired
                        && (account.getAuthRevision() != token.authRevision() || !eligibility.isEligible(account)))) {
                    throw rejected();
                }
            });
        } catch (ApexBankException rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            throw unavailable();
        }
    }

    private Rotation issue(VerifiedRefreshToken token, Predicate<UserRole> allowedRole) {
        var account = accounts.findByIdForUpdate(token.userId()).orElseThrow(SessionService::rejected);
        if (cardRevealEnabled && !store.claimRotation(token.tokenId(), token.expiresAt())) {
            throw rejected();
        }
        if (account.getAuthRevision() != token.authRevision()
                || !allowedRole.test(account.getRole())
                || !token.expiresAt().isAfter(clock.instant()) || !eligibility.isEligible(account)) {
            throw rejected();
        }
        UUID generation = reactivation.accessGeneration(account);
        boolean bindSession = bindCustomerSession && account.getRole() == UserRole.CUSTOMER;
        var access = bindSession ? null : generation == null ? tokens.issueAccessToken(account.getId(), account.getRole())
                : tokens.issueManagerAccessToken(account.getId(), generation);
        var refresh = tokens.issueRefreshToken(account.getId(), account.getAuthRevision());
        if (bindSession) {
            access = tokens.issueCustomerSessionAccessToken(account.getId(), refresh.tokenValue());
        }
        return new Rotation(requireCredential(access.tokenValue()), Objects.requireNonNull(access.expiresAt()),
                requireCredential(refresh.tokenValue()));
    }

    private VerifiedRefreshToken verify(String credential, UUID expectedUserId,
                                        Function<String, VerifiedRefreshToken> verifier) {
        if (credential == null || credential.length() > 4096 || credential.isBlank()) {
            throw rejected();
        }
        VerifiedRefreshToken result;
        try {
            result = Objects.requireNonNull(verifier.apply(credential));
        } catch (TokenOperations.InvalidTokenException invalid) {
            throw rejected();
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "SESSION_CREDENTIAL_VERIFICATION_UNAVAILABLE")
                    .addKeyValue("outcome", "FAILED").log("Session credential verification temporarily unavailable");
            throw unavailable();
        }
        if (expectedUserId != null && !expectedUserId.equals(result.userId())) {
            throw rejected();
        }
        return result;
    }

    private static String requireCredential(String credential) {
        if (credential == null || credential.isBlank()) {
            throw new IllegalStateException("Session signing returned no credential");
        }
        return credential;
    }

    private static void requireStandaloneExecution() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Session management requires standalone execution");
        }
    }

    private static ApexBankException rejected() {
        return new ApexBankException("INVALID_REFRESH_TOKEN", HttpStatus.UNAUTHORIZED,
                "The refresh credential is invalid.");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("SESSION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Session functionality is temporarily unavailable.");
    }

    public record Rotation(String accessToken, Instant expiresAt,
                           @JsonIgnore String refreshToken) {
        @Override public String toString() { return "SessionRotation[REDACTED]"; }
    }
}
