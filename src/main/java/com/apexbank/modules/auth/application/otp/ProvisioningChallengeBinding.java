package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore.EligibleManager;
import com.apexbank.modules.auth.infrastructure.persistence.identity.PendingEmployeeProvisioningStore.Pending;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class ProvisioningChallengeBinding {
    private ProvisioningChallengeBinding() { }

    record Route(OtpPurpose purpose, UUID employeeId) {
        UserRole intendedRole(TargetState target) {
            return switch (purpose) {
                case ADMIN_CREATE_MANAGER, ADMIN_REACTIVATE_MANAGER -> UserRole.MANAGER;
                case ADMIN_CREATE_ADMIN -> UserRole.ADMIN;
                case ADMIN_REISSUE_INVITATION -> target.role();
                default -> throw new IllegalArgumentException("Invalid provisioning purpose");
            };
        }
    }

    record TargetState(UUID accountId, long revision, String email, UserRole role, UUID pendingId,
                       long invitationGeneration, UUID deactivationGeneration) {
        static TargetState fromPending(Pending pending) {
            return new TargetState(pending.accountId(), pending.revision(), pending.email(), pending.role(),
                    pending.id(), pending.generation(), pending.reenrollmentGeneration());
        }

        static TargetState fromInactive(EligibleManager target) {
            return new TargetState(target.accountId(), target.revision(), target.email(), UserRole.MANAGER,
                    null, 0, target.generation());
        }

        @Override public String toString() { return "ProvisioningTargetState[REDACTED]"; }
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
        if (challenge.getPurpose() != OtpPurpose.ADMIN_REISSUE_INVITATION
                && challenge.getPurpose() != OtpPurpose.ADMIN_REACTIVATE_MANAGER) {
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
                                      TargetState target, String fingerprint, String keyDigest) {
        Map<String, Object> context = new HashMap<>();
        context.put("version", 1);
        context.put("authRevision", admin.revision());
        context.put("targetRole", route.intendedRole(target).name());
        context.put("binding", hasher.bindProvisioningStepUp(authorization(reference, admin, route, target, fingerprint, keyDigest)));
        if (route.employeeId() != null) {
            context.put("employeeId", route.employeeId().toString());
        }
        return Map.copyOf(context);
    }

    static boolean matches(HmacOtpCodeHasher hasher, OtpChallenge challenge, Admin admin, Route route, TargetState target) {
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
                && route.intendedRole(target).name().equals(context.get("targetRole"))
                && context.get("binding") instanceof String binding
                && hasher.matchesProvisioningStepUp(authorization(challenge.getChallengeReference(), admin, route, target,
                        challenge.getRequestFingerprint(), challenge.getIdempotencyKey()), binding);
    }

    static boolean ownedBy(OtpChallenge challenge, UUID ownerId) {
        return challenge.getUserAccount() != null && ownerId.equals(challenge.getUserAccount().getId());
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static String authorization(UUID reference, Admin admin, Route route, TargetState target,
                                        String fingerprint, String keyDigest) {
        var fields = RequestFingerprint.builder("ADMIN_PROVISIONING_STEP_UP_V1")
                .uuid("challenge", reference).uuid("admin", admin.id())
                .uuid("adminEmployee", admin.destination().employeeId())
                .text("adminRole", admin.account().getRole().name()).longValue("revision", admin.revision())
                .text("adminEmail", admin.email()).text("purpose", route.purpose().name())
                .text("targetRole", route.intendedRole(target).name())
                .text("fingerprint", fingerprint).text("keyDigest", keyDigest);
        if (target != null) {
            fields.uuid("targetEmployee", route.employeeId()).uuid("targetAccount", target.accountId());
            if (target.pendingId() != null) {
                fields.uuid("pending", target.pendingId()).longValue("generation", target.invitationGeneration());
            }
            fields.longValue("targetRevision", target.revision()).text("targetEmail", target.email());
            if (target.deactivationGeneration() != null) {
                fields.uuid("deactivationGeneration", target.deactivationGeneration());
            }
        }
        return fields.build().digest();
    }
}
