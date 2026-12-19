package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.Destination;
import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

final class OtpIssuanceTestSupport {

    private OtpIssuanceTestSupport() {
    }

    static void customerDestination(AuthenticationEmailResolver resolver, Optional<String> email) {
        when(resolver.resolve(any())).thenReturn(email);
        when(resolver.resolveDestination(any())).thenReturn(email.map(address -> new Destination(address, null)));
    }

    // OTP-layer fixtures deliberately isolate password verification. Full login
    // initiation tests exercise actual password and identity verification.
    static VerifiedLoginState evidence(UserAccountRepository accounts, UUID ownerId) {
        return ownerId == null ? null : accounts.findById(ownerId)
                .map(account -> new FixtureEvidence(account.getId(), account.getRole(), account.getAuthRevision()))
                .orElse(null);
    }

    private record FixtureEvidence(UUID accountId, UserRole role, long revision) implements VerifiedLoginState {
        @Override public boolean matches(UserAccount account) {
            return account != null && accountId.equals(account.getId()) && role == account.getRole()
                    && revision == account.getAuthRevision() && account.getStatus() == UserAccountStatus.ACTIVE;
        }
    }

    static String identifier(
            UUID ownerId,
            OtpPurpose purpose
    ) {

        UUID value = ownerId == null
                ? UUID.randomUUID() : ownerId;

        return purpose == OtpPurpose.FORGOT_USER_ID
                ? value + "@example.com"
                : "customer-" + value;
    }

    static String digest(String canonicalIdentifier) {

        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonicalIdentifier.getBytes(
                                    StandardCharsets.UTF_8))
            );

        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static Map<String, Object> context(
            UserAccount owner,
            OtpPurpose purpose
    ) {

        if (purpose == OtpPurpose.LOGIN) {
            return LoginChallengeState.context(owner);
        }
        if (purpose == OtpPurpose.CUSTOMER_PHONE_NUMBER_CHANGE) {
            return Map.of("userAccountId", owner.getId().toString(), "generation", "d".repeat(64) + ":",
                    "authRevision", Long.toString(owner.getAuthRevision()));
        }
        if (purpose == OtpPurpose.CUSTOMER_UPI_PIN_MANAGEMENT) {
            return Map.of("customerId", UUID.randomUUID().toString(), "generation", "UNCONFIGURED", "authRevision", "1");
        }
        if (purpose.isCardAction()) {
            return Map.of("cardId", UUID.randomUUID().toString(), "generation", "ISSUED", "authRevision", "1");
        }
        if (purpose.isLoanAction()) {
            return Map.of("loanSubjectId", UUID.randomUUID().toString(), "generation", "d".repeat(64), "authRevision", "1");
        }
        if (purpose.isCustomerBoundAction()) {
            return Map.of("accountId", UUID.randomUUID().toString(), "generation", "ACTIVE:1", "authRevision", "1");
        }
        if (purpose.isProvisioningStepUp() || purpose == OtpPurpose.EMPLOYEE_CHANGE_PASSWORD) {
            return Map.of("version", 1, "binding", "c".repeat(64));
        }
        if (purpose != OtpPurpose.FORGOT_USER_ID
                && purpose != OtpPurpose.FORGOT_PASSWORD) {
            return null;
        }

        String submitted = identifier(
                owner == null ? null : owner.getId(),
                purpose
        );

        String canonical =
                OtpRecoveryIdentity.canonicalIdentifier(
                        purpose, submitted);

        return new OtpRecoveryIdentity(
                digest(OtpRecoveryIdentity.bindingIdentifier(purpose, submitted)),
                digest("rate:" + canonical)
        ).toContextPayload();
    }
}
