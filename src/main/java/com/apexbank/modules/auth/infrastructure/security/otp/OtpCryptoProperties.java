
package com.apexbank.modules.auth.infrastructure.security.otp;

import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.auth.otp")
public record OtpCryptoProperties(
        boolean enabled,
        String hmacKey
) {

    byte[] decodeHmacKey() {
        if (hmacKey == null || hmacKey.isBlank()) {
            throw invalidKey();
        }

        try {
            return Base64.getDecoder().decode(hmacKey);

        } catch (IllegalArgumentException exception) {
            throw invalidKey();
        }
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException(
                "Invalid OTP HMAC secret key"
        );
    }

    @Override
    public String toString() {
        return "OtpCryptoProperties[enabled="
                + enabled
                + ", hmacKey=REDACTED]";
    }
}
