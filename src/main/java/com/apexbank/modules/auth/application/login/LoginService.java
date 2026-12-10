package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.login.LoginAbuseProtection.Outcome;
import com.apexbank.modules.auth.application.login.LoginCredentialVerifier.VerifiedIdentity;
import com.apexbank.shared.exception.ApexBankException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal first-stage login only. Not an authenticated principal or token. */
@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "apexbank.auth.login", name = "enabled",
        havingValue = "true", matchIfMissing = false)
final class LoginService {

    private final LoginAbuseProtection abuseProtection;
    private final LoginCredentialVerifier credentialVerifier;
    private final AuditRecorder auditRecorder;
    private final TransactionTemplate auditTransaction;

    LoginService(LoginAbuseProtection abuseProtection,
                 LoginCredentialVerifier credentialVerifier,
                 AuditRecorder auditRecorder,
                 PlatformTransactionManager transactionManager) {
        this.abuseProtection = abuseProtection;
        this.credentialVerifier = credentialVerifier;
        this.auditRecorder = auditRecorder;
        this.auditTransaction = new TransactionTemplate(transactionManager);
        this.auditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.auditTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * trustedClientIp is supplied by a trusted server-side boundary, never by the
     * login request body. No OTP, token, security context or last-login update occurs.
     * The result is process-local, not a client-facing response. Later issuance
     * MUST revalidate its credential state and eligibility under the account lock.
     */
    VerifiedIdentity verifyCredentials(String loginId, String password,
                                       String trustedClientIp) {
        return verifyCredentials(loginId, password, trustedClientIp, LoginAudience.CUSTOMER);
    }

    VerifiedIdentity verifyEmployeeCredentials(String loginId, String password, String trustedClientIp) {
        return verifyCredentials(loginId, password, trustedClientIp, LoginAudience.EMPLOYEE);
    }

    private VerifiedIdentity verifyCredentials(String loginId, String password, String trustedClientIp,
                                               LoginAudience audience) {
        requireStandaloneExecution();
        LoginCredentials credentials = new LoginCredentials(loginId, password);
        var reservation = audience == LoginAudience.EMPLOYEE
                ? abuseProtection.admitEmployee(credentials.loginId(), trustedClientIp)
                : abuseProtection.admit(credentials.loginId(), trustedClientIp);

        if (reservation == null) {
            throw new ApexBankException("LOGIN_RATE_LIMIT_UNAVAILABLE",
                    HttpStatus.SERVICE_UNAVAILABLE, "Authentication is temporarily unavailable.");
        }

        // On a technical failure, leave the reservation charged until expiry.
        // Do not count an infrastructure failure as an incorrect password or retry
        // an ambiguous Redis operation. No acceptance result can escape that path.
        var verified = credentialVerifier.verify(credentials, audience);
        abuseProtection.settle(reservation, verified.isPresent()
                ? Outcome.CREDENTIALS_ACCEPTED : Outcome.CREDENTIALS_REJECTED);

        if (verified.isEmpty()) {
            log.atWarn().addKeyValue("event", "LOGIN_CREDENTIALS_REJECTED")
                    .addKeyValue("operation", "LOGIN_CREDENTIAL_VERIFICATION")
                    .addKeyValue("outcome", "REJECTED")
                    .addKeyValue("errorCode", "AUTHENTICATION_FAILED")
                    .log("Login credentials rejected");
            throw authenticationFailed();
        }

        VerifiedIdentity identity = verified.orElseThrow();
        try {
            // A historical first-stage event, not a successful login or an actor event.
            auditTransaction.executeWithoutResult(status -> auditRecorder.recordSystemEvent(
                    "LOGIN_CREDENTIALS_ACCEPTED", "USER_ACCOUNT", identity.accountId().toString()));
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "LOGIN_CREDENTIAL_AUDIT_UNAVAILABLE")
                    .addKeyValue("operation", "LOGIN_CREDENTIAL_VERIFICATION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "AUTHENTICATION_UNAVAILABLE")
                    .log("Login credential audit unavailable");
            throw new ApexBankException("AUTHENTICATION_UNAVAILABLE",
                    HttpStatus.SERVICE_UNAVAILABLE, "Authentication is temporarily unavailable.");
        }

        // TransactionTemplate has committed the historical first-stage audit event.
        log.atInfo().addKeyValue("event", "LOGIN_CREDENTIALS_ACCEPTED")
                .addKeyValue("operation", "LOGIN_CREDENTIAL_VERIFICATION")
                .addKeyValue("outcome", "CREDENTIALS_ACCEPTED")
                .log("Login credentials accepted; authentication incomplete");
        return identity;
    }

    private static ApexBankException authenticationFailed() {
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED,
                "Authentication failed.");
    }

    private static void requireStandaloneExecution() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "Login must execute outside an active transaction");
        }
    }
}
