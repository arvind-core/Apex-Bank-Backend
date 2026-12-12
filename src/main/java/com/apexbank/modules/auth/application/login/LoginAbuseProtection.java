package com.apexbank.modules.auth.application.login;

/**
 * Internal distributed login abuse-protection contract.
 *
 * Admission and settlement do not establish authentication.
 * Both operations must execute outside database transactions.
 */
public interface LoginAbuseProtection {

    /**
     * Opaque capability representing an admitted attempt.
     *
     * Implementations must not expose Redis keys,
     * login identifiers or client addresses.
     */
    interface Reservation {
    }

    enum Outcome {

        CREDENTIALS_ACCEPTED,

        CREDENTIALS_REJECTED
    }

    Reservation admit(
            String normalizedLoginId,
            String trustedClientIp
    );

    /** Reserves capacity in both global and employee scopes atomically. */
    Reservation admitEmployee(String normalizedLoginId, String trustedClientIp);

    void settle(
            Reservation reservation,
            Outcome outcome
    );
}
