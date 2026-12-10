package com.apexbank.modules.auth.infrastructure.security.otp;

import java.security.SecureRandom;
import com.apexbank.modules.auth.domain.otp.OtpCodeLength;

public final class SecureRandomOtpGenerator {

    private final SecureRandom secureRandom;

    public SecureRandomOtpGenerator(SecureRandom secureRandom) {
        if (secureRandom == null) {
            throw new IllegalArgumentException(
                    "Secure random source is required"
            );
        }

        this.secureRandom = secureRandom;
    }

    public String generate(int length) {
        if (!OtpCodeLength.isSupported(length)) {
            throw new IllegalArgumentException(
                    "Unsupported OTP code length"
            );
        }

        StringBuilder code = new StringBuilder(length);

        for (int i = 0; i < length; i++) {
            code.append(secureRandom.nextInt(10));
        }

        return code.toString();
    }
}
