package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

final class OtpIssuanceTestSupport {

    private OtpIssuanceTestSupport() {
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
