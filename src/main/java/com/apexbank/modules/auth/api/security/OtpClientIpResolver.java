package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
public final class OtpClientIpResolver {

    private final Environment environment;

    OtpClientIpResolver(Environment environment) {
        this.environment = environment;
    }

    public String resolve(HttpServletRequest request) {

        boolean directConnectionEnvironment =
                environment.acceptsProfiles(
                        Profiles.of(
                                "local & !prod",
                                "test & !prod"
                        )
                );

        String forwardingStrategy =
                environment.getProperty(
                        "server.forward-headers-strategy"
                );

        if (!directConnectionEnvironment
                || !"none".equalsIgnoreCase(forwardingStrategy)
                || request == null) {

            throw unavailable();
        }

        String remoteAddress = request.getRemoteAddr();

        if (remoteAddress == null || remoteAddress.isBlank()) {
            throw unavailable();
        }

        return remoteAddress;
    }

    private static ApexBankException unavailable() {

        return new ApexBankException(
                "OTP_CLIENT_IP_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );
    }
}