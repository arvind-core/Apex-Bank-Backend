package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.util.Map;

/** Versioned durable LOGIN context. No password or credential-derived material. */
final class LoginChallengeState {
    private LoginChallengeState() { }

    static Map<String, Object> context(UserAccount owner, Destination destination) {
        if (owner.getRole().isEmployee()) {
            return Map.of("version", 2, "authRevision", jsonRevision(owner.getAuthRevision()), "role", owner.getRole().name(),
                    "employeeId", destination.employeeId().toString());
        }
        return context(owner);
    }

    static Map<String, Object> context(UserAccount owner) {
        if (owner.getRole() != UserRole.CUSTOMER) {
            throw new IllegalArgumentException("Employee login requires an employee binding");
        }
        return Map.of("version", 1, "authRevision", jsonRevision(owner.getAuthRevision()), "role", owner.getRole().name());
    }

    private static Number jsonRevision(long revision) {
        if (revision <= Integer.MAX_VALUE) return Integer.valueOf((int) revision);
        return Long.valueOf(revision);
    }

    static boolean matches(OtpChallenge challenge, UserAccount owner, Destination destination) {
        return owner != null && owner.getStatus() == UserAccountStatus.ACTIVE
                && owner.getAuthRevision() > 0 && destination != null
                && challenge.getPurpose() == OtpPurpose.LOGIN
                && challenge.getUserAccount() != null
                && owner.getId().equals(challenge.getUserAccount().getId())
                && matches(challenge, owner.getAuthRevision(), owner.getRole(), destination);
    }

    static boolean matches(OtpChallenge challenge, VerifiedLoginState state, Destination destination) {
        return matches(challenge, state.revision(), state.role(), destination);
    }

    private static boolean matches(OtpChallenge challenge, long revision, UserRole role, Destination destination) {
        Map<String, Object> context = challenge.getContextPayload();
        if (context == null || !destination.email().equals(challenge.getTargetEmail())
                || !integerEquals(context.get("authRevision"), revision) || !role.name().equals(context.get("role"))) {
            return false;
        }
        if (role.isEmployee()) {
            return context.size() == 4 && integerEquals(context.get("version"), 2)
                    && destination.employeeId() != null
                    && destination.employeeId().toString().equals(context.get("employeeId"));
        }
        return context.size() == 3 && integerEquals(context.get("version"), 1);
    }

    private static boolean integerEquals(Object value, long expected) {
        return (value instanceof Integer || value instanceof Long
                || value instanceof java.math.BigInteger)
                && Long.toString(expected).equals(value.toString());
    }
}
