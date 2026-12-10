package com.apexbank.modules.auth.application.otp;

import com.apexbank.shared.exception.ApexBankException;
import java.net.InetAddress;
import org.springframework.http.HttpStatus;

record OtpRequestContext(String clientIp) {

    OtpRequestContext {

        if (clientIp == null
                || clientIp.isBlank()
                || clientIp.length() > 64
                || clientIp.contains("%")) {

            throw invalidAddress();
        }

        try {
            InetAddress address = InetAddress.ofLiteral(clientIp);

            if (address.isAnyLocalAddress()
                    || address.isMulticastAddress()) {
                throw invalidAddress();
            }

            clientIp = address.getHostAddress();

        } catch (IllegalArgumentException exception) {
            throw invalidAddress();
        }
    }

    static OtpRequestContext fromTrustedIp(String trustedClientIp) {
        try {
            return new OtpRequestContext(trustedClientIp);
        } catch (IllegalArgumentException exception) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
    }

    private static IllegalArgumentException invalidAddress() {
        return new IllegalArgumentException(
                "Valid trusted client IP is required"
        );
    }

    @Override
    public String toString() {
        return "OtpRequestContext[REDACTED]";
    }
}