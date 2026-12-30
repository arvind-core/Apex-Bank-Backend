package com.apexbank.shared.security;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

/** Origin restriction for direct and ingress-authenticated authentication requests. */
public final class AuthBrowserOrigin {
    private AuthBrowserOrigin() { }

    public static void requireSameOrigin(HttpServletRequest request) {
        var origins = Collections.list(request.getHeaders(HttpHeaders.ORIGIN));
        var fetchSites = Collections.list(request.getHeaders("Sec-Fetch-Site"));
        if ((!origins.isEmpty() && !matchesOrigin(request, origins))
                || (!fetchSites.isEmpty() && !fetchSites.equals(List.of("same-origin")))) {
            throw denied();
        }
    }

    public static void requireSessionRequest(HttpServletRequest request) {
        requireSameOrigin(request);
        // A cross-origin browser form cannot send this header. Cross-origin preflight is denied.
        if (!Collections.list(request.getHeaders("X-ApexBank-Session")).equals(List.of("1"))) {
            throw denied();
        }
    }

    private static boolean matchesOrigin(HttpServletRequest request, List<String> origins) {
        var verified = ProductionIngress.verified(request);
        if (verified != null) {
            return origins.equals(List.of(verified.origin()));
        }
        String host = request.getServerName();
        if (!"localhost".equalsIgnoreCase(host) && !"127.0.0.1".equals(host)) {
            return false;
        }
        // Session and login activation require direct servlet connections with forwarding disabled.
        int port = request.getLocalPort();
        boolean secure = request.isSecure();
        String scheme = secure ? "https" : "http";
        String suffix = port == (secure ? 443 : 80) ? "" : ":" + port;
        return origins.equals(List.of(scheme + "://" + host.toLowerCase(java.util.Locale.ROOT) + suffix));
    }

    private static ApexBankException denied() {
        return new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
    }
}
