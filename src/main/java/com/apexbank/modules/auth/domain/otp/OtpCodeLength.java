package com.apexbank.modules.auth.domain.otp;

public final class OtpCodeLength {

    public static final int MAX_LENGTH = 12;

    private OtpCodeLength() {
    }

    public static boolean isSupported(int length) {
        return length > 0 && length <= MAX_LENGTH;
    }
}