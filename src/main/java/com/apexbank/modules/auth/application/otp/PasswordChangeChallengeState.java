package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.util.Map;
import java.util.regex.Pattern;

final class PasswordChangeChallengeState {
    private static final String VERSION = "passwordChangeBindingVersion";
    private static final Pattern BINDING_FORMAT = Pattern.compile("[0-9a-f]{64}");

    private PasswordChangeChallengeState() { }

    static Map<String, Object> context(long revision, String binding) {
        return Map.of(VERSION, 1, "authRevision", revision, "passwordBinding", binding);
    }

    static boolean isVersioned(OtpChallenge challenge) {
        var context = challenge.getContextPayload();
        return context != null && context.containsKey(VERSION);
    }

    static String binding(OtpChallenge challenge) {
        return (String) challenge.getContextPayload().get("passwordBinding");
    }

    static boolean matches(OtpChallenge challenge, UserAccount owner, String email) {
        var context = challenge.getContextPayload();
        if (challenge.getPurpose() != OtpPurpose.CHANGE_PASSWORD || owner.getRole() != UserRole.CUSTOMER
                || email == null || !email.equals(challenge.getTargetEmail())
                || challenge.getUserAccount() == null || !owner.getId().equals(challenge.getUserAccount().getId())
                || challenge.getRequestFingerprint() != null || challenge.getIdempotencyKey() != null
                || context == null || context.size() != 3 || !Integer.valueOf(1).equals(context.get(VERSION))
                || !(context.get("passwordBinding") instanceof String binding)
                || !BINDING_FORMAT.matcher(binding).matches()) {
            return false;
        }
        var revision = context.get("authRevision");
        return (revision instanceof Integer || revision instanceof Long)
                && ((Number) revision).longValue() == owner.getAuthRevision();
    }
}
