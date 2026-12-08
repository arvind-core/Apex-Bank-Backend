package com.apexbank.shared.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Enumeration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;

import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;

@Slf4j
final class StrictBearerTokenResolver
        implements BearerTokenResolver {

    private static final int MAX_TOKEN_LENGTH = 4096;

    private static final String BEARER_PREFIX = "Bearer ";

    private static final Pattern BEARER_PATTERN =
            Pattern.compile(
                    "(?i:Bearer) "
                            + "([A-Za-z0-9_-]+"
                            + "\\.[A-Za-z0-9_-]+"
                            + "\\.[A-Za-z0-9_-]+)"
            );

    @Override
    public String resolve(HttpServletRequest request) {

        Enumeration<String> headers =
                request.getHeaders(HttpHeaders.AUTHORIZATION);

        if (headers == null || !headers.hasMoreElements()) {
            return null;
        }

        String authorization = headers.nextElement();

        if (headers.hasMoreElements()
                || authorization == null
                || authorization.length()
                > BEARER_PREFIX.length() + MAX_TOKEN_LENGTH) {

            throw invalidBearerCredential();
        }

        Matcher matcher =
                BEARER_PATTERN.matcher(authorization);

        if (!matcher.matches()) {
            throw invalidBearerCredential();
        }

        return matcher.group(1);
    }

    private static OAuth2AuthenticationException invalidBearerCredential() {

        log.atWarn()
                .addKeyValue(
                        "event",
                        "JWT_BEARER_CREDENTIAL_REJECTED"
                )
                .addKeyValue(
                        "operation",
                        "JWT_AUTHENTICATION"
                )
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue(
                        "reason",
                        "INVALID_AUTHORIZATION_HEADER"
                )
                .log("Bearer credential rejected");

        return new OAuth2AuthenticationException(
                new OAuth2Error(
                        "invalid_token",
                        "Invalid bearer credential",
                        null
                )
        );
    }
}
