package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore.Pending;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class ProvisioningChallengeBinding {
    private ProvisioningChallengeBinding() { }

    record Route(OtpPurpose purpose, UUID employeeId) {
        UserRole intendedRole(Pending pending) {
            return switch (purpose) {
                case ADMIN_CREATE_MANAGER -> UserRole.MANAGER;
                case ADMIN_CREATE_ADMIN -> UserRole.ADMIN;
                case ADMIN_REISSUE_INVITATION -> pending.role();
                default -> throw new IllegalArgumentException("Invalid provisioning purpose");
            };
        }
    }

    record Admin(UserAccount account, Destination destination) {
        UUID id() { return account.getId(); }
        long revision() { return account.getAuthRevision(); }
        String email() { return destination.email(); }

        @Override public String toString() { return "ProvisioningAdmin[REDACTED]"; }
    }

    static Route route(OtpChallenge challenge) {
        if (!challenge.getPurpose().isProvisioningStepUp()) {
            return null;
        }
        if (challenge.getPurpose() != OtpPurpose.ADMIN_REISSUE_INVITATION) {
            return new Route(challenge.getPurpose(), null);
        }
        var context = challenge.getContextPayload();
        if (context == null || !(context.get("employeeId") instanceof String value) || value.length() != 36) {
            return null;
        }
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equals(value) ? new Route(challenge.getPurpose(), id) : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static Map<String, Object> context(HmacOtpCodeHasher hasher, UUID reference, Admin admin, Route route,
                                      Pending pending, String fingerprint, String keyDigest) {
        Map<String, Object> context = new HashMap<>();
        context.put("version", 1);
        context.put("authRevision", admin.revision());
        context.put("targetRole", route.intendedRole(pending).name());
        context.put("binding", hasher.bindProvisioningStepUp(authorization(reference, admin, route, pending, fingerprint, keyDigest)));
        if (route.employeeId() != null) {
            context.put("employeeId", route.employeeId().toString());
        }
        return Map.copyOf(context);
    }

    static boolean matches(HmacOtpCodeHasher hasher, OtpChallenge challenge, Admin admin, Route route, Pending pending) {
        if (!route.equals(route(challenge)) || !ownedBy(challenge, admin.id())
                || !admin.email().equals(challenge.getTargetEmail())
                || !digest(challenge.getRequestFingerprint()) || !digest(challenge.getIdempotencyKey())) {
            return false;
        }
        Map<String, Object> context = challenge.getContextPayload();
        return context != null && context.size() == (route.employeeId() == null ? 4 : 5)
                && Integer.valueOf(1).equals(context.get("version"))
                && context.get("authRevision") instanceof Number revision
                && Long.toString(admin.revision()).equals(revision.toString())
                && route.intendedRole(pending).name().equals(context.get("targetRole"))
                && context.get("binding") instanceof String binding
                && hasher.matchesProvisioningStepUp(authorization(challenge.getChallengeReference(), admin, route, pending,
                        challenge.getRequestFingerprint(), challenge.getIdempotencyKey()), binding);
    }

    static boolean ownedBy(OtpChallenge challenge, UUID ownerId) {
        return challenge.getUserAccount() != null && ownerId.equals(challenge.getUserAccount().getId());
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static String authorization(UUID reference, Admin admin, Route route, Pending pending,
                                        String fingerprint, String keyDigest) {
        var fields = RequestFingerprint.builder("ADMIN_PROVISIONING_STEP_UP_V1")
                .uuid("challenge", reference).uuid("admin", admin.id())
                .uuid("adminEmployee", admin.destination().employeeId())
                .text("adminRole", admin.account().getRole().name()).longValue("revision", admin.revision())
                .text("adminEmail", admin.email()).text("purpose", route.purpose().name())
                .text("targetRole", route.intendedRole(pending).name())
                .text("fingerprint", fingerprint).text("keyDigest", keyDigest);
        if (pending != null) {
            fields.uuid("targetEmployee", route.employeeId()).uuid("targetAccount", pending.accountId())
                    .uuid("pending", pending.id()).longValue("generation", pending.generation())
                    .longValue("targetRevision", pending.revision()).text("targetEmail", pending.email());
        }
        return fields.build().digest();
    }
}
