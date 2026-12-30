package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.security.AuthHttpActivation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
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
        return AuthHttpActivation.requireTrustedClientIp(environment, request);
    }
}
