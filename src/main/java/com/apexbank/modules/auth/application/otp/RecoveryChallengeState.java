package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.util.HashMap;
import java.util.Map;

final class RecoveryChallengeState {
    private static final String VERSION = "recoveryBindingVersion";
    private static final String REVISION = "authRevision";

    private RecoveryChallengeState() { }

    static Map<String, Object> context(OtpRecoveryIdentity identity, UserAccount owner) {
        var context = new HashMap<>(identity.toContextPayload());
        context.put(VERSION, 1);
        context.put(REVISION, owner.getAuthRevision());
        return Map.copyOf(context);
    }

    static boolean isBound(OtpChallenge challenge) {
        var context = challenge.getContextPayload();
        return context != null && (context.containsKey(VERSION) || context.containsKey(REVISION));
    }

    static boolean isRecoveryPurpose(OtpPurpose purpose) {
        return purpose == OtpPurpose.FORGOT_USER_ID || purpose == OtpPurpose.FORGOT_PASSWORD;
    }

    static boolean matches(OtpChallenge challenge, UserAccount owner, String destination,
                           OtpAbuseProtection abuse) {
        if (!matches(challenge, owner, destination)) {
            return false;
        }
        String identifier = challenge.getPurpose() == OtpPurpose.FORGOT_USER_ID ? destination : owner.getLoginId();
        return OtpRecoveryIdentity.fromContextPayload(challenge.getContextPayload())
                .filter(abuse.bindRecovery(challenge.getPurpose(), identifier)::equals)
                .isPresent();
    }

    static boolean matches(OtpChallenge challenge, UserAccount owner, String destination) {
        var context = challenge.getContextPayload();
        if (challenge.isRecoverySuppressed() || owner == null || destination == null || owner.getRole() != UserRole.CUSTOMER
                || challenge.getUserAccount() == null || !owner.getId().equals(challenge.getUserAccount().getId())
                || !destination.equals(challenge.getTargetEmail()) || context == null || context.size() != 4
                || !Integer.valueOf(1).equals(context.get(VERSION))
                || OtpRecoveryIdentity.fromContextPayload(context).isEmpty()) {
            return false;
        }
        var revision = context.get(REVISION);
        return (revision instanceof Long || revision instanceof Integer)
                && ((Number) revision).longValue() == owner.getAuthRevision();
    }
}
