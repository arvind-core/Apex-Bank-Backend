package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

@Service
@RequiredArgsConstructor
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
class RegistrationIdentityValidator {

    private final UserAccountRepository
            userAccountRepository;

    private final CustomerIdentityService
            customerIdentityService;

    NormalizedIdentity normalize(
            RegistrationInput input
    ) {

        if (input == null) {
            throw invalidRegistrationInput();
        }

        try {

            String loginId =
                    UserAccount.normalizeLoginId(
                            input.loginId()
                    );

            CustomerIdentityService.Profile profile =
                    customerIdentityService.normalizeProfile(
                            input.profile()
                    );

            CustomerIdentityService.Address address =
                    profile.address();

            requireWellFormedUnicode(
                    loginId,
                    profile.fullName(),
                    profile.email(),
                    profile.phoneNumber(),
                    profile.nickname(),
                    address.line1(),
                    address.line2(),
                    address.city(),
                    address.state(),
                    address.postalCode(),
                    address.country()
            );

            return new NormalizedIdentity(
                    loginId,
                    profile
            );

        } catch (IllegalArgumentException exception) {

            throw invalidRegistrationInput();
        }
    }

    void requireAvailableIdentifiers(
            NormalizedIdentity identity
    ) {

        if (identity == null) {
            throw invalidRegistrationInput();
        }

        if (userAccountRepository.existsByLoginId(
                identity.loginId()
        )) {

            throw new ApexBankException(
                    "LOGIN_ID_ALREADY_IN_USE",
                    HttpStatus.CONFLICT,
                    "The requested login ID is already in use."
            );
        }

        if (customerIdentityService.existsByEmail(
                identity.profile().email()
        )) {

            throw new ApexBankException(
                    "EMAIL_ALREADY_IN_USE",
                    HttpStatus.CONFLICT,
                    "The requested email is already in use."
            );
        }

        if (customerIdentityService.existsByPhoneNumber(
                identity.profile().phoneNumber()
        )) {

            throw new ApexBankException(
                    "MOBILE_NUMBER_ALREADY_IN_USE",
                    HttpStatus.CONFLICT,
                    "The requested mobile number is already in use."
            );
        }
    }

    private static void requireWellFormedUnicode(
            String... values
    ) {

        var encoder = StandardCharsets.UTF_8.newEncoder();

        for (String value : values) {

            if (value != null
                    && !encoder.canEncode(value)) {

                throw new IllegalArgumentException(
                        "Invalid registration text encoding"
                );
            }
        }
    }

    private static ApexBankException
    invalidRegistrationInput() {

        return new ApexBankException(
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST,
                "One or more registration fields are invalid."
        );
    }

    record NormalizedIdentity(
            String loginId,
            CustomerIdentityService.Profile profile
    ) {

        @Override
        public String toString() {

            return "NormalizedRegistrationIdentity[REDACTED]";
        }
    }
}