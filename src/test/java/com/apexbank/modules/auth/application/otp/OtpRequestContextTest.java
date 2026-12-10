package com.apexbank.modules.auth.application.otp;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpRequestContextTest {

    @Test
    void acceptsIpv4Address() {

        var context =
                new OtpRequestContext("192.0.2.10");

        assertThat(context.clientIp())
                .isEqualTo("192.0.2.10");
    }

    @Test
    void normalizesEquivalentIpv6Addresses() {

        var first =
                new OtpRequestContext("2001:db8::1");

        var second = new OtpRequestContext(
                "2001:0db8:0000:0000:0000:0000:0000:0001"
        );

        assertThat(first).isEqualTo(second);
    }

    @Test
    void normalizesIpv4MappedIpv6Address() {

        assertThat(new OtpRequestContext(
                "::ffff:192.0.2.10"
        )).isEqualTo(
                new OtpRequestContext("192.0.2.10")
        );
    }

    @Test
    void rejectsInvalidOrMissingAddresses() {

        String[] invalidAddresses = {
                null,
                "",
                "localhost",
                "example.com",
                "999.0.0.1",
                "192.0.2.10, 192.0.2.20",
                "192.0.2.10:8080",
                "fe80::1%eth0",
                "0.0.0.0",
                "::",
                "224.0.0.1",
                "ff02::1"
        };

        for (String address : invalidAddresses) {

            assertThatThrownBy(() ->
                    new OtpRequestContext(address))
                    .isInstanceOf(
                            IllegalArgumentException.class);
        }
    }

    @Test
    void stringRepresentationRedactsAddress() {

        var context =
                new OtpRequestContext("192.0.2.10");

        assertThat(context.toString())
                .doesNotContain("192.0.2.10");
    }
}
