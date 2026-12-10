package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
class EmailChangeAccountAccess {
    private final UserAccountRepository accounts;
    private final OtpChallengeRepository challenges;
    private final CustomerIdentityService customers;
    private final AuthenticationEmailResolver emails;
    private final HmacOtpCodeHasher signer;

    Owner lockCustomer(UUID ownerId) {
        var account = accounts.findByIdForUpdate(ownerId)
                .filter(row -> row.getRole() == UserRole.CUSTOMER)
                .orElseThrow(EmailChangeAccountAccess::accessDenied);
        String email = emails.resolve(account).orElseThrow(EmailChangeAccountAccess::accessDenied);
        UUID customerId = customers.findCustomerIdByUserAccountId(ownerId)
                .orElseThrow(EmailChangeAccountAccess::accessDenied);
        return new Owner(account, customerId, email);
    }

    OtpChallenge lockChallenge(Owner owner, UUID reference, OtpPurpose purpose) {
        return challenges.findOwnedChallengeForUpdate(reference, owner.id())
                .filter(row -> row.getPurpose() == purpose)
                .orElseThrow(EmailChangeAccountAccess::invalidChallenge);
    }

    EmailChangeChallengeState readBinding(Owner owner, OtpChallenge challenge) {
        return EmailChangeChallengeState.read(challenge, owner.id(), signer)
                .orElseThrow(EmailChangeAccountAccess::invalidChallenge);
    }

    EmailChangeChallengeState requireBinding(Owner owner, OtpChallenge challenge) {
        var binding = readBinding(owner, challenge);
        if (!owner.matches(binding)) {
            throw invalidChallenge();
        }
        return binding;
    }

    String normalize(String proposedEmail) {
        if (proposedEmail == null || !StandardCharsets.UTF_8.newEncoder().canEncode(proposedEmail)) {
            throw invalidEmail("A valid proposed email is required.");
        }
        try {
            return customers.normalizeAndValidateEmail(proposedEmail);
        } catch (IllegalArgumentException invalidInput) {
            throw invalidEmail("A valid proposed email is required.");
        }
    }

    void requireAvailable(String target) {
        if (customers.existsByEmail(target)) {
            throw emailAlreadyInUse();
        }
    }

    static Optional<UUID> customerActor(AuthenticatedIdentity actor) {
        return actor != null && UserRole.CUSTOMER.name().equals(actor.role())
                ? Optional.ofNullable(actor.userId()) : Optional.empty();
    }

    static ApexBankException invalidEmail(String message) {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, message);
    }

    static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    static ApexBankException accessDenied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }

    static ApexBankException emailAlreadyInUse() {
        return new ApexBankException("EMAIL_ALREADY_IN_USE", HttpStatus.CONFLICT, "The proposed email is already in use.");
    }

    static ApexBankException authenticationUnavailable() {
        return new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication is temporarily unavailable.");
    }

    record Owner(UserAccount account, UUID customerId, String email) {
        UUID id() {
            return account.getId();
        }

        boolean matches(EmailChangeChallengeState binding) {
            return binding.matchesCustomer(customerId, account.getAuthRevision(), email);
        }

        @Override public String toString() { return "EmailChangeOwner[REDACTED]"; }
    }
}
