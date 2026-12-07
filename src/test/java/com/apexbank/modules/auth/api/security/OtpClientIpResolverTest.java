package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpClientIpResolverTest {

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void acceptsDirectConnections(String profile) {

        var resolver = resolver(profile, "none");

        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");

        assertThat(resolver.resolve(request))
                .isEqualTo("127.0.0.1");
    }

    @Test
    void ignoresUntrustedForwardedHeaders() {

        var resolver = resolver("test", "none");

        var request = new MockHttpServletRequest();

        request.setRemoteAddr("192.0.2.10");

        request.addHeader(
                "X-Forwarded-For",
                "203.0.113.50"
        );

        request.addHeader(
                "Forwarded",
                "for=203.0.113.51"
        );

        request.addHeader(
                "X-Real-IP",
                "203.0.113.52"
        );

        request.addParameter(
                "clientIp",
                "203.0.113.53"
        );

        assertThat(resolver.resolve(request))
                .isEqualTo("192.0.2.10");
    }

    @ParameterizedTest
    @ValueSource(strings = {"framework", "native"})
    void rejectsUnverifiedForwardingStrategies(
            String strategy
    ) {
        assertUnavailable(
                resolver("test", strategy),
                new MockHttpServletRequest()
        );
    }

    @Test
    void rejectsProductionDirectMode() {

        assertUnavailable(
                resolver("prod", "none"),
                new MockHttpServletRequest()
        );
    }

    @Test
    void rejectsProductionFrameworkMode() {

        assertUnavailable(
                resolver("prod", "framework"),
                new MockHttpServletRequest()
        );
    }

    @Test
    void rejectsMixedProductionAndTestProfiles() {

        var environment = new MockEnvironment()
                .withProperty(
                        "server.forward-headers-strategy",
                        "none"
                );

        environment.setActiveProfiles("prod", "test");

        assertUnavailable(
                new OtpClientIpResolver(environment),
                new MockHttpServletRequest()
        );
    }

    @Test
    void rejectsMissingForwardingConfiguration() {

        var environment = new MockEnvironment();

        environment.setActiveProfiles("test");

        assertUnavailable(
                new OtpClientIpResolver(environment),
                new MockHttpServletRequest()
        );
    }

    @Test
    void rejectsMissingTransportAddress() {

        var request = new MockHttpServletRequest();

        request.setRemoteAddr("");

        request.addHeader(
                "X-Forwarded-For",
                "192.0.2.10"
        );

        assertUnavailable(
                resolver("test", "none"),
                request
        );
    }

    private static OtpClientIpResolver resolver(
            String profile,
            String strategy
    ) {
        var environment = new MockEnvironment()
                .withProperty(
                        "server.forward-headers-strategy",
                        strategy
                );

        environment.setActiveProfiles(profile);

        return new OtpClientIpResolver(environment);
    }

    private static void assertUnavailable(
            OtpClientIpResolver resolver,
            MockHttpServletRequest request
    ) {
        assertThatThrownBy(() -> resolver.resolve(request))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "OTP_CLIENT_IP_UNAVAILABLE"
                                    );

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );
                        }
                );
    }
}