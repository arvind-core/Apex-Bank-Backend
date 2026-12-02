package com.apexbank.modules.auth.application;

enum OtpVerificationOutcome {

    VERIFIED,
    INVALID_CHALLENGE,
    CHALLENGE_EXPIRED,
    INVALID_OTP,
    OTP_ATTEMPTS_EXCEEDED
}