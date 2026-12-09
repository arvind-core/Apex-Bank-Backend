package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.util.Map;

/** Versioned durable LOGIN context. No password or credential-derived material. */
final class LoginChallengeState {
    private LoginChallengeState() { }

    static Map<String, Object> context(UserAccount owner) {
        long revision = owner.getAuthRevision();
        Number jsonRevision;
        if (revision <= Integer.MAX_VALUE) jsonRevision = Integer.valueOf((int) revision);
        else jsonRevision = Long.valueOf(revision);
        return Map.of("version", 1, "authRevision", jsonRevision, "role", owner.getRole().name());
    }

    static boolean matches(OtpChallenge challenge, UserAccount owner, String email) {
        return owner != null && owner.getStatus() == UserAccountStatus.ACTIVE
                && owner.getAuthRevision() > 0 && email != null
                && challenge.getPurpose() == OtpPurpose.LOGIN
                && challenge.getUserAccount() != null
                && owner.getId().equals(challenge.getUserAccount().getId())
                && email.equals(challenge.getTargetEmail())
                && matchesContext(challenge, owner.getAuthRevision(), owner.getRole().name());
    }

    static boolean matches(OtpChallenge challenge, VerifiedLoginState state) {
        return matchesContext(challenge, state.revision(), state.role().name());
    }

    private static boolean matchesContext(OtpChallenge challenge, long revision, String role) {
        Map<String, Object> context = challenge.getContextPayload();
        return context != null && context.size() == 3
                && integerEquals(context.get("version"), 1)
                && integerEquals(context.get("authRevision"), revision)
                && role.equals(context.get("role"));
    }

    private static boolean integerEquals(Object value, long expected) {
        return (value instanceof Integer || value instanceof Long
                || value instanceof java.math.BigInteger)
                && Long.toString(expected).equals(value.toString());
    }
}
