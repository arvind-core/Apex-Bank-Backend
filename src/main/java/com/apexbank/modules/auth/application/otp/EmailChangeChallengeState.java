package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

record EmailChangeChallengeState(UUID customerId, long revision, String originalEmail,
                                 String newEmail, UUID currentChallengeId) {
    static final List<OtpPurpose> PURPOSES = List.of(
            OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT, OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW);

    static boolean isEmailChangePurpose(OtpPurpose purpose) {
        return purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT || purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW;
    }

    Map<String, Object> signedPayload(UUID challengeId, UUID ownerId, OtpPurpose purpose, HmacOtpCodeHasher signer) {
        return Map.of(
                "emailChangeBindingVersion", 1,
                "role", UserRole.CUSTOMER.name(),
                "customerId", customerId.toString(),
                "authRevision", revision,
                "originalEmail", originalEmail,
                "newEmail", newEmail,
                "currentChallengeId", currentChallengeId.toString(),
                "emailBinding", signer.bindEmailChange(authorization(challengeId, ownerId, purpose)));
    }

    static Optional<EmailChangeChallengeState> read(OtpChallenge challenge, UUID ownerId, HmacOtpCodeHasher signer) {
        var data = challenge.getContextPayload();
        OtpPurpose purpose = challenge.getPurpose();
        if (!isEmailChangePurpose(purpose) || challenge.getUserAccount() == null
                || !ownerId.equals(challenge.getUserAccount().getId())
                || challenge.getRequestFingerprint() != null || challenge.getIdempotencyKey() != null
                || data == null || data.size() != 8 || !Integer.valueOf(1).equals(data.get("emailChangeBindingVersion"))
                || !UserRole.CUSTOMER.name().equals(data.get("role"))
                || !(data.get("customerId") instanceof String customer)
                || !(data.get("authRevision") instanceof Integer || data.get("authRevision") instanceof Long)
                || !(data.get("originalEmail") instanceof String original)
                || !(data.get("newEmail") instanceof String proposed)
                || !(data.get("currentChallengeId") instanceof String current)
                || !(data.get("emailBinding") instanceof String binding)
                || !isSafeEmail(original) || !isSafeEmail(proposed) || original.equals(proposed)) {
            return Optional.empty();
        }
        try {
            var state = new EmailChangeChallengeState(UUID.fromString(customer),
                    ((Number) data.get("authRevision")).longValue(), original, proposed, UUID.fromString(current));
            UUID challengeId = challenge.getChallengeReference();
            boolean currentStage = purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT;
            return state.revision() > 0 && customer.equals(state.customerId().toString())
                    && current.equals(state.currentChallengeId().toString())
                    && currentStage == challengeId.equals(state.currentChallengeId())
                    && state.destination(purpose).equals(challenge.getTargetEmail())
                    && signer.matchesEmailChange(state.authorization(challengeId, ownerId, purpose), binding)
                    ? Optional.of(state) : Optional.empty();
        } catch (IllegalArgumentException malformedContext) {
            return Optional.empty();
        }
    }

    boolean matchesCustomer(UUID customerId, long revision, String originalEmail) {
        return this.customerId.equals(customerId) && this.revision == revision && this.originalEmail.equals(originalEmail);
    }

    String destination(OtpPurpose purpose) {
        return purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT ? originalEmail : newEmail;
    }

    private String authorization(UUID challengeId, UUID ownerId, OtpPurpose purpose) {
        return String.join("\0", challengeId.toString(), ownerId.toString(), purpose.name(), UserRole.CUSTOMER.name(),
                customerId.toString(), Long.toString(revision), originalEmail, newEmail, currentChallengeId.toString());
    }

    private static boolean isSafeEmail(String email) {
        return !email.isEmpty() && email.length() <= 254 && email.indexOf('\0') < 0
                && StandardCharsets.UTF_8.newEncoder().canEncode(email);
    }

    @Override
    public String toString() {
        return "EmailChangeChallengeState[REDACTED]";
    }
}
