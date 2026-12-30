package com.apexbank.shared.security;

import com.apexbank.shared.scheduling.Production;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.filter.OncePerRequestFilter;

final class ProductionIngress extends OncePerRequestFilter {
    private static final String VERIFIED = ProductionIngress.class.getName() + ".verified";
    private static final List<String> SINGLE = List.of("Authorization", "Content-Type",
            "X-Trace-Id", "Cookie", "Origin", "Sec-Fetch-Site", "X-ApexBank-Session", "Host", "Content-Length");
    private final ApiAccessDeniedHandler denied;
    private final byte[] token;
    private final String origin;

    record Verified(String ip, String origin) {}

    static Verified verified(HttpServletRequest request) {
        return (Verified) request.getAttribute(VERIFIED);
    }

    static boolean enabled(Environment env) {
        if (!env.matchesProfiles("prod") || !env.getProperty("apexbank.production.http-enabled", boolean.class, false)) {
            return false;
        }
        if (!Production.enabled(env)) {
            throw new IllegalStateException("Production HTTP requires only the prod profile and APEXBANK_PRODUCTION_ENABLED=true");
        }
        if (!"none".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy"))
                || !env.getProperty("APEX_INGRESS_TOKEN", "").matches("[0-9a-f]{64}")
                || !validOrigin(env.getProperty("APEX_PUBLIC_ORIGIN", ""))) {
            throw new IllegalStateException("Invalid production HTTP profile, forwarding, ingress token or public origin");
        }
        return true;
    }

    private static boolean validOrigin(String value) {
        try {
            URI uri = URI.create(value);
            int port = uri.getPort();
            return !value.contains("%") && uri.getHost() != null && port != 0 && port <= 65535
                    && value.equals("https://" + uri.getHost() + (port == -1 ? "" : ":" + port));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    ProductionIngress(Environment env, ApiAccessDeniedHandler denied) {
        this.denied = denied;
        if (!enabled(env)) {
            throw new IllegalStateException("Production HTTP must be enabled");
        }
        this.token = env.getRequiredProperty("APEX_INGRESS_TOKEN").getBytes(StandardCharsets.US_ASCII);
        this.origin = env.getRequiredProperty("APEX_PUBLIC_ORIGIN");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = request.getRequestURI();
        if ("GET".equals(request.getMethod()) && path.equals("/actuator/health/liveness")) {
            chain.doFilter(request, response);
            return;
        }
        String ip = path.startsWith("/api/v1/") ? authenticate(request) : null;
        if (ip == null) {
            denied.handle(request, response, new AccessDeniedException("Access denied"));
            return;
        }
        // Preserve the API's validation error only after authenticating the proxy.
        if (ambiguous(request, "Idempotency-Key")) {
            denied.ambiguousHeaders(request, response);
            return;
        }
        request.setAttribute(VERIFIED, new Verified(ip, origin));
        chain.doFilter(request, response);
    }

    private String authenticate(HttpServletRequest request) {
        var tokens = Collections.list(request.getHeaders("X-Apex-Ingress-Token"));
        var addresses = Collections.list(request.getHeaders("X-Apex-Client-IP"));
        if (tokens.size() != 1 || addresses.size() != 1
                || !MessageDigest.isEqual(token, tokens.getFirst().getBytes(StandardCharsets.UTF_8))
                || !validHeaders(request)) {
            return null;
        }
        String ip = addresses.getFirst();
        if (!ip.matches("[0-9A-Fa-f:.]{2,45}")) {
            return null;
        }
        String tail = ip.substring(ip.lastIndexOf(':') + 1);
        if (ip.contains(".") && !tail.matches("(?:0|[1-9][0-9]{0,2})(?:[.](?:0|[1-9][0-9]{0,2})){3}")) {
            return null;
        }
        if (!ip.contains(":") && !ip.contains(".")) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(ip).getHostAddress();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean ambiguous(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        return values.hasMoreElements() && (values.nextElement().contains(",") || values.hasMoreElements());
    }

    private boolean validHeaders(HttpServletRequest request) {
        for (String name : SINGLE) {
            if (ambiguous(request, name)) {
                return false;
            }
        }
        String length = request.getHeader("Content-Length");
        String site = request.getHeader("Sec-Fetch-Site");
        String supplied = request.getHeader("Origin");
        if (length != null && (!length.matches("[0-9]{1,18}")
                || Long.parseLong(length) != request.getContentLengthLong())) {
            return false;
        }
        // Multipart has its own bounded reader. JSON binding must not buffer arbitrary input.
        long size = request.getContentLengthLong();
        String type = request.getContentType();
        boolean json = type != null && type.toLowerCase(java.util.Locale.ROOT).contains("json");
        return (!json || size >= 0 && size <= 1_048_576)
                && request.getHeader("Transfer-Encoding") == null && request.getHeader("Content-Encoding") == null
                && (site == null || site.equals("same-origin")) && (supplied == null || supplied.equals(origin));
    }
}
