package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.identity.IdentityEligibilityService;
import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.shared.exception.ApexBankException;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Component
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.login",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
final class LoginCredentialVerifier {

    private final UserAccountRepository accountRepository;

    private final IdentityEligibilityService eligibilityService;

    private final LoginPasswordVerifier passwordVerifier;

    private final TransactionTemplate readTransaction;

    private final TransactionTemplate revalidationTransaction;

    LoginCredentialVerifier(
            UserAccountRepository accountRepository,
            IdentityEligibilityService eligibilityService,
            LoginPasswordVerifier passwordVerifier,
            PlatformTransactionManager transactionManager
    ) {

        this.accountRepository = accountRepository;
        this.eligibilityService = eligibilityService;
        this.passwordVerifier = passwordVerifier;

        this.readTransaction =
                createTransaction(transactionManager, true);

        this.revalidationTransaction =
                createTransaction(transactionManager, false);
    }

    /**
     * Internal credential verification only.
     *
     * Mandatory abuse-protection admission must already
     * have succeeded before this method is invoked.
     *
     * A successful result does not establish authentication.
     */
    Optional<VerifiedIdentity> verify(
            LoginCredentials credentials, LoginAudience audience
    ) {

        requireStandaloneExecution();

        Objects.requireNonNull(
                credentials,
                "Login credentials are required"
        );

        CredentialSnapshot snapshot =
                loadSnapshot(credentials.loginId());

        boolean permitted = snapshot != null && audience.permits(snapshot.role());
        boolean matches = passwordVerifier.matches(credentials, permitted ? snapshot.passwordHash() : null);

        if (!matches
                || !permitted
                || snapshot.accountId() == null
                || snapshot.role() == null
                || snapshot.status() != UserAccountStatus.ACTIVE
                || snapshot.updatedAt() == null
                || snapshot.authRevision() <= 0
                || !credentials.loginId().equals(
                snapshot.loginId()
        )) {

            return Optional.empty();
        }

        return revalidate(snapshot);
    }

    private CredentialSnapshot loadSnapshot(
            String normalizedLoginId
    ) {

        try {

            return readTransaction.execute(status ->

                    accountRepository
                            .findByLoginId(normalizedLoginId)
                            .map(CredentialSnapshot::from)
                            .orElse(null)
            );

        } catch (RuntimeException exception) {

            throw verificationUnavailable(
                    "CREDENTIAL_LOOKUP_FAILED"
            );
        }
    }

    private Optional<VerifiedIdentity> revalidate(
            CredentialSnapshot snapshot
    ) {

        try {

            return Objects.requireNonNull(

                    revalidationTransaction.execute(status ->

                            accountRepository
                                    .findByIdForUpdate(
                                            snapshot.accountId()
                                    )
                                    .filter(snapshot::matchesCurrentState)
                                    .filter(eligibilityService::isEligible)
                                    .map(VerifiedIdentity::new)
                    )
            );

        } catch (RuntimeException exception) {

            throw verificationUnavailable(
                    "CREDENTIAL_REVALIDATION_FAILED"
            );
        }
    }

    private static TransactionTemplate createTransaction(
            PlatformTransactionManager transactionManager,
            boolean readOnly
    ) {

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );

        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        transaction.setReadOnly(readOnly);

        return transaction;
    }

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()

                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "Login credential verification must execute "
                            + "outside an active transaction"
            );
        }
    }

    private static ApexBankException verificationUnavailable(
            String reason
    ) {

        log.atError()
                .addKeyValue(
                        "event",
                        "LOGIN_CREDENTIAL_VERIFICATION_UNAVAILABLE"
                )
                .addKeyValue(
                        "operation",
                        "LOGIN_CREDENTIAL_VERIFICATION"
                )
                .addKeyValue("outcome", "FAILED")
                .addKeyValue("reason", reason)
                .addKeyValue(
                        "errorCode",
                        "AUTHENTICATION_UNAVAILABLE"
                )
                .log("Login credential verification unavailable");

        return new ApexBankException(

                "AUTHENTICATION_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE,

                "Authentication is temporarily unavailable."
        );
    }

    private record CredentialSnapshot(

            UUID accountId,

            String loginId,

            String passwordHash,

            UserRole role,

            UserAccountStatus status,

            Instant updatedAt,

            long authRevision

    ) {

        private static CredentialSnapshot from(
                UserAccount account
        ) {

            return new CredentialSnapshot(

                    account.getId(),

                    account.getLoginId(),

                    account.getPasswordHash(),

                    account.getRole(),

                    account.getStatus(),

                    account.getUpdatedAt(),

                    account.getAuthRevision()
            );
        }

        private boolean matchesCurrentState(
                UserAccount account
        ) {

            return accountId.equals(account.getId())

                    && Objects.equals(
                    loginId,
                    account.getLoginId()
            )

                    && Objects.equals(
                    passwordHash,
                    account.getPasswordHash()
            )

                    && role == account.getRole()

                    && status == account.getStatus()

                    && account.getStatus()
                    == UserAccountStatus.ACTIVE

                    && authRevision == account.getAuthRevision()

                    && updatedAt.equals(
                    account.getUpdatedAt()
            );
        }

        @Override
        public String toString() {

            return "CredentialSnapshot[REDACTED]";
        }
    }

    static final class VerifiedIdentity implements VerifiedLoginState {

        private final UUID accountId;

        private final UserRole role;

        private final Instant accountUpdatedAt;

        private final long authRevision;

        // Internal, process-local credential-state evidence. Not a raw password
        // hash, not a client token, not persisted and never exposed or logged.
        private final byte[] credentialFingerprint;

        private VerifiedIdentity(UserAccount account) {

            this.accountId = Objects.requireNonNull(account.getId());
            this.role = Objects.requireNonNull(account.getRole());
            this.accountUpdatedAt = Objects.requireNonNull(account.getUpdatedAt());
            this.authRevision = account.getAuthRevision();
            this.credentialFingerprint = fingerprint(account);
        }

        /**
         * A later continuation must call this under the authoritative account
         * lock AND independently recheck identity eligibility. This method
         * alone does not authorize issuance or establish authentication.
         */
        boolean matchesCurrentState(UserAccount account) {

            return account != null
                    && accountId.equals(account.getId())
                    && role == account.getRole()
                    && account.getStatus() == UserAccountStatus.ACTIVE
                    && authRevision > 0
                    && authRevision == account.getAuthRevision()
                    && accountUpdatedAt.equals(account.getUpdatedAt())
                    && account.getLoginId() != null
                    && account.getPasswordHash() != null
                    && MessageDigest.isEqual(credentialFingerprint, fingerprint(account));
        }

        private static byte[] fingerprint(UserAccount account) {

            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(account.getLoginId().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                return digest.digest(account.getPasswordHash().getBytes(StandardCharsets.UTF_8));
            } catch (NoSuchAlgorithmException exception) {
                throw new IllegalStateException("Credential-state verification unavailable");
            }
        }

        @Override
        public UUID accountId() {

            return accountId;
        }

        VerifiedLoginState loginState() {
            return this;
        }

        @Override
        public long revision() {
            return authRevision;
        }

        @Override
        public boolean matches(UserAccount lockedAccount) {
            return matchesCurrentState(lockedAccount);
        }

        long authRevision() {
            return authRevision;
        }

        @Override
        public UserRole role() {

            return role;
        }

        @Override
        public String toString() {

            return "VerifiedIdentity[REDACTED]";
        }
    }
}
