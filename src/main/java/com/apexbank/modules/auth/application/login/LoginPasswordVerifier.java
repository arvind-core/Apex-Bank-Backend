package com.apexbank.modules.auth.application.login;

import com.apexbank.shared.exception.ApexBankException;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Base64;
import java.util.Objects;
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
final class LoginPasswordVerifier {

    private static final String SUPPORTED_HASH_PREFIX =
            "$argon2id$v=19$m=19456,t=2,p=1$";

    private static final int SALT_LENGTH_BYTES = 16;

    private static final int HASH_LENGTH_BYTES = 32;

    private static final int MAX_STORED_HASH_LENGTH = 255;

    private final PasswordEncoder passwordEncoder;

    private final String dummyHash;

    LoginPasswordVerifier(
            PasswordEncoder passwordEncoder
    ) {

        this.passwordEncoder =
                Objects.requireNonNull(passwordEncoder);

        String generatedHash;

        try {

            generatedHash = passwordEncoder.encode(
                    UUID.randomUUID().toString()
            );

        } catch (RuntimeException exception) {

            throw initializationFailed();
        }

        if (!isSupportedHash(generatedHash)) {

            throw initializationFailed();
        }

        this.dummyHash = generatedHash;
    }

    /**
     * Verifies credentials without establishing authentication.
     *
     * A null stored hash represents an unknown identity.
     * The caller must execute this operation outside database
     * transactions and after mandatory abuse-protection admission.
     */
    boolean matches(
            LoginCredentials credentials,
            String storedHash
    ) {

        requireStandaloneExecution();

        Objects.requireNonNull(
                credentials,
                "Login credentials are required"
        );

        if (storedHash == null) {

            performMatch(
                    credentials.password(),
                    dummyHash
            );

            return false;
        }

        if (!isSupportedHash(storedHash)) {

            performMatch(
                    credentials.password(),
                    dummyHash
            );

            log.atWarn()
                    .addKeyValue(
                            "event",
                            "LOGIN_STORED_CREDENTIAL_INVALID"
                    )
                    .addKeyValue(
                            "operation",
                            "LOGIN_PASSWORD_VERIFICATION"
                    )
                    .addKeyValue("outcome", "REJECTED")
                    .addKeyValue(
                            "reason",
                            "UNSUPPORTED_STORED_HASH"
                    )
                    .log("Stored login credential rejected");

            return false;
        }

        return performMatch(
                credentials.password(),
                storedHash
        );
    }

    private boolean performMatch(
            String rawPassword,
            String encodedPassword
    ) {

        try {

            return passwordEncoder.matches(
                    rawPassword,
                    encodedPassword
            );

        } catch (RuntimeException exception) {

            throw verificationUnavailable();
        }
    }

    private static boolean isSupportedHash(
            String encodedPassword
    ) {

        if (encodedPassword == null
                || encodedPassword.length()
                > MAX_STORED_HASH_LENGTH
                || !encodedPassword.startsWith(
                SUPPORTED_HASH_PREFIX
        )) {

            return false;
        }

        String encodedMaterial =
                encodedPassword.substring(
                        SUPPORTED_HASH_PREFIX.length()
                );

        String[] parts =
                encodedMaterial.split("\\$", -1);

        return parts.length == 2

                && isCanonicalBase64(
                parts[0],
                SALT_LENGTH_BYTES
        )

                && isCanonicalBase64(
                parts[1],
                HASH_LENGTH_BYTES
        );
    }

    private static boolean isCanonicalBase64(
            String encoded,
            int expectedLength
    ) {

        try {

            byte[] decoded =
                    Base64.getDecoder().decode(encoded);

            return decoded.length == expectedLength

                    && Base64.getEncoder()
                    .withoutPadding()
                    .encodeToString(decoded)
                    .equals(encoded);

        } catch (IllegalArgumentException exception) {

            return false;
        }
    }

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()

                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "Login password verification must execute "
                            + "outside an active transaction"
            );
        }
    }

    private static IllegalStateException initializationFailed() {

        return new IllegalStateException(
                "Login password verifier initialization failed"
        );
    }

    private static ApexBankException verificationUnavailable() {

        log.atError()
                .addKeyValue(
                        "event",
                        "LOGIN_PASSWORD_VERIFICATION_UNAVAILABLE"
                )
                .addKeyValue(
                        "operation",
                        "LOGIN_PASSWORD_VERIFICATION"
                )
                .addKeyValue("outcome", "FAILED")
                .addKeyValue(
                        "errorCode",
                        "AUTHENTICATION_UNAVAILABLE"
                )
                .log("Login password verification unavailable");

        return new ApexBankException(

                "AUTHENTICATION_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE,

                "Authentication is temporarily unavailable."
        );
    }
}
