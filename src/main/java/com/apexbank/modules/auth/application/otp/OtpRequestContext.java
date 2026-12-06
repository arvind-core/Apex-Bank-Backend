package com.apexbank.modules.auth.application.otp;

import java.net.InetAddress;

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