package com.apexbank.modules.auth.infrastructure.security;

import java.security.SecureRandom;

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
        if (length <= 0) {
            throw new IllegalArgumentException(
                    "OTP length must be positive"
            );
        }

        StringBuilder code = new StringBuilder(length);

        for (int i = 0; i < length; i++) {
            code.append(secureRandom.nextInt(10));
        }

        return code.toString();
    }
}
