package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimitProperties.Rule;
import com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
public class UpiPinOperations {
    private static final String HMAC = "HmacSHA256";
    private static final Pattern PIN_FORMAT = Pattern.compile("[0-9]{6}");

    private final CustomerAccountOtp otp;
    private final CustomerIdentityService customers;
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final OtpRateLimiter attempts;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;
    private final SecretKeySpec pepper;
    private final Rule attemptRule;

    UpiPinOperations(CustomerAccountOtp otp, CustomerIdentityService customers, JdbcClient jdbc,
                     PasswordEncoder passwords, OtpRateLimiter attempts, AuditRecorder audit,
                     PlatformTransactionManager transactions,
                     @Value("${apexbank.upi.pin.pepper:}") String configuredPepper,
                     @Value("${apexbank.upi.pin.max-attempts:5}") int maxAttempts,
                     @Value("${apexbank.upi.pin.block-seconds:900}") long blockSeconds) {
        this.otp = otp;
        this.customers = customers;
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.attempts = attempts;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.pepper = decodePepper(configuredPepper);
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw new IllegalArgumentException("UPI PIN failed-attempt threshold must be between 1 and 10");
        }
        this.attemptRule = new Rule(maxAttempts, Duration.ofSeconds(blockSeconds));
    }

    public Optional<Challenge> submit(AuthenticatedIdentity actor, Operation operation, String currentPin, String newPin,
                                      UUID verification, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        requirePin(newPin);
        if (operation == Operation.CHANGE) {
            requirePin(currentPin);
        }
        requirePepper();

        var result = transaction.execute(status -> {
            var state = lockState(actor);
            requireSetupState(operation, state);
            PinCheck check = operation == Operation.CHANGE ? checkPin(state, currentPin) : PinCheck.ACCEPTED;
            if (check == PinCheck.ACCEPTED && verification != null) {
                otp.consumePin(state.owner(), state.customerId(), state.generation(),
                        intent(state, operation, newPin), operation.name(), verification);
                replace(state, newPin);
                recordPinChange(state, operation);
            }
            return new Submission(check, state.customerId(), state.generation(), state.owner().getAuthRevision());
        });
        requireAccepted(result.check());
        if (verification != null) {
            return Optional.empty();
        }

        String fingerprint = intent(actor.userId(), result.customerId(), operation, newPin);
        return Optional.of(otp.startPin(actor, result.customerId(), fingerprint, operation.name(), trustedIp, () -> {
            var current = lockState(actor);
            if (!result.customerId().equals(current.customerId()) || !result.generation().equals(current.generation())
                    || result.authRevision() != current.owner().getAuthRevision()) {
                throw verificationRequired();
            }
            return current.generation();
        }));
    }

    public Challenge verifyChallenge(AuthenticatedIdentity actor, UUID challengeId, String code, String trustedIp) {
        requirePepper();
        return otp.verifyPin(actor, challengeId, code, trustedIp, () -> lockState(actor).generation());
    }

    /** Produces short-lived in-process evidence for the current payment request. */
    public PaymentProof authenticateForPayment(AuthenticatedIdentity actor, String pin) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        requirePin(pin);
        requirePepper();
        var result = transaction.execute(status -> {
            var state = lockState(actor);
            var check = checkPin(state, pin);
            return new Submission(check, state.customerId(), state.generation(), state.owner().getAuthRevision());
        });
        requireAccepted(result.check());
        return new PaymentProof(actor.userId(), result.customerId(), UUID.fromString(result.generation()),
                result.authRevision());
    }

    /** The payment calls this before acquiring account rows, then holds the user lock through settlement. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCurrentPaymentProof(AuthenticatedIdentity actor, PaymentProof proof) {
        var state = lockState(actor);
        if (proof == null || !proof.userId.equals(state.owner().getId()) || !proof.customerId.equals(state.customerId())
                || state.credential() == null || !proof.revision.equals(state.credential().revision())
                || proof.authRevision != state.owner().getAuthRevision()) {
            throw invalidPin();
        }
        if (!attempts.allowsUpiPinAttempt(state.owner().getId(), attemptRule)) {
            throw blocked();
        }
    }

    private PinState lockState(AuthenticatedIdentity actor) {
        var owner = otp.lockOwner(actor);
        UUID customer = customers.lockAccountCustomer(owner.getId())
                .orElseThrow(UpiPinOperations::verificationRequired).customerId();
        var credential = jdbc.sql("SELECT revision, pin_hash FROM customer_upi_pin WHERE customer_id = :customer")
                .param("customer", customer)
                .query((row, index) -> new Credential(row.getObject("revision", UUID.class), row.getString("pin_hash")))
                .optional().orElse(null);
        return new PinState(owner, customer, credential);
    }

    private PinCheck checkPin(PinState state, String pin) {
        if (state.credential() == null) {
            return PinCheck.NOT_SET;
        }
        UUID owner = state.owner().getId();
        if (!attempts.allowsUpiPinAttempt(owner, attemptRule)) {
            return PinCheck.BLOCKED;
        }
        if (passwords.matches(credentialInput(state.customerId(), pin), state.credential().hash())) {
            return PinCheck.ACCEPTED;
        }
        boolean blocked = attempts.recordUpiPinFailure(owner, attemptRule);
        recordPinAttempt(state, "UPI_PIN_ATTEMPT_FAILED");
        if (blocked) {
            recordPinAttempt(state, "UPI_PIN_TEMPORARILY_BLOCKED");
        }
        return blocked ? PinCheck.BLOCKED : PinCheck.INVALID;
    }

    private void replace(PinState state, String pin) {
        String hash = passwords.encode(credentialInput(state.customerId(), pin));
        var statement = state.credential() == null
                ? jdbc.sql("""
                        INSERT INTO customer_upi_pin (customer_id, revision, pin_hash, updated_at)
                        VALUES (:customer, :revision, :hash, clock_timestamp())
                        """)
                : jdbc.sql("""
                        UPDATE customer_upi_pin SET revision = :revision, pin_hash = :hash, updated_at = clock_timestamp()
                        WHERE customer_id = :customer AND revision = :previous
                        """).param("previous", state.credential().revision());
        int changed = statement.param("customer", state.customerId()).param("revision", UUID.randomUUID())
                .param("hash", hash).update();
        if (changed != 1) {
            throw verificationRequired();
        }
    }

    private void recordPinChange(PinState state, Operation operation) {
        audit.recordActorOutcome(state.owner().getId(), state.owner().getRole().name(), null,
                "UPI_PIN_" + operation.name(), "CUSTOMER_UPI_PIN", state.customerId().toString(),
                AuditCommunication.user(NotificationType.UPI_PIN_CHANGED, state.owner().getId(), state.customerId()));
    }

    private void recordPinAttempt(PinState state, String action) {
        audit.recordActorEvent(state.owner().getId(), state.owner().getRole().name(), null,
                action, "CUSTOMER_UPI_PIN", state.customerId().toString());
    }

    private static void requireSetupState(Operation operation, PinState state) {
        if (operation == Operation.SETUP && state.credential() != null) {
            throw new ApexBankException("UPI_PIN_ALREADY_SET", HttpStatus.CONFLICT, "A UPI PIN is already set.");
        }
        if (operation != Operation.SETUP && state.credential() == null) {
            throw notSet();
        }
    }

    private static void requireAccepted(PinCheck check) {
        switch (check) {
            case ACCEPTED -> { }
            case NOT_SET -> throw notSet();
            case BLOCKED -> throw blocked();
            case INVALID -> throw invalidPin();
        }
    }

    private String intent(PinState state, Operation operation, String pin) {
        return intent(state.owner().getId(), state.customerId(), operation, pin);
    }

    private String intent(UUID owner, UUID customer, Operation operation, String pin) {
        return mac("apexbank:upi-pin:intent:v1:" + owner + ":" + customer + ":" + operation.name() + ":" + pin);
    }

    private String credentialInput(UUID customer, String pin) {
        return mac("apexbank:upi-pin:credential:v1:" + customer + ":" + pin);
    }

    private String mac(String message) {
        try {
            var mac = Mac.getInstance(HMAC);
            mac.init(pepper);
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException unavailable) {
            throw unavailable();
        }
    }

    private void requirePepper() {
        if (pepper == null) {
            throw unavailable();
        }
    }

    private static SecretKeySpec decodePepper(String configured) {
        if (configured.isBlank()) {
            return null;
        }
        byte[] decoded = null;
        try {
            decoded = Base64.getDecoder().decode(configured);
            if (decoded.length == 32 && !Arrays.equals(decoded, new byte[32])) {
                return new SecretKeySpec(decoded, HMAC);
            }
        } catch (IllegalArgumentException invalid) {
            // Report the configuration error without including the secret.
        } finally {
            if (decoded != null) {
                Arrays.fill(decoded, (byte) 0);
            }
        }
        throw new IllegalArgumentException("UPI PIN pepper must be a Base64-encoded nonzero 32-byte secret");
    }

    private static void requirePin(String pin) {
        if (pin == null || !PIN_FORMAT.matcher(pin).matches()) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A six-digit PIN string is required.");
        }
    }

    private static ApexBankException invalidPin() {
        return new ApexBankException("INVALID_UPI_PIN", HttpStatus.FORBIDDEN, "The UPI PIN is invalid.");
    }

    private static ApexBankException blocked() {
        return new ApexBankException("UPI_PIN_TEMPORARILY_BLOCKED", HttpStatus.TOO_MANY_REQUESTS,
                "UPI PIN verification is temporarily blocked.");
    }

    private static ApexBankException notSet() {
        return new ApexBankException("UPI_PIN_NOT_SET", HttpStatus.CONFLICT, "Set up a UPI PIN first.");
    }

    private static ApexBankException verificationRequired() {
        return new ApexBankException("STRONG_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                "Current verification is required for this UPI PIN action.");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("UPI_PIN_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "UPI PIN verification is temporarily unavailable.");
    }

    public enum Operation { SETUP, CHANGE, RESET }

    public static final class PaymentProof {
        private final UUID userId;
        private final UUID customerId;
        private final UUID revision;
        private final long authRevision;

        private PaymentProof(UUID userId, UUID customerId, UUID revision, long authRevision) {
            this.userId = userId;
            this.customerId = customerId;
            this.revision = revision;
            this.authRevision = authRevision;
        }

        public UUID revision() {
            return revision;
        }

        public long authRevision() {
            return authRevision;
        }
    }

    private enum PinCheck { ACCEPTED, NOT_SET, BLOCKED, INVALID }

    private record Submission(PinCheck check, UUID customerId, String generation, long authRevision) {}

    private record PinState(UserAccount owner, UUID customerId, Credential credential) {
        String generation() {
            return credential == null ? "UNCONFIGURED" : credential.revision().toString();
        }
    }

    private record Credential(UUID revision, String hash) {
        @Override
        public String toString() {
            return "UpiPinCredential[REDACTED]";
        }
    }
}
