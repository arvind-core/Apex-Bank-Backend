package com.apexbank.shared.security;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StrictBearerTokenResolverTest {

    private static final String TOKEN = "aaa.bbb.ccc";

    private final StrictBearerTokenResolver resolver =
            new StrictBearerTokenResolver();

    @Test
    void absentAuthorizationHeaderProducesNoCredential() {

        var request = new MockHttpServletRequest();

        assertThat(resolver.resolve(request)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Bearer",
            "bearer",
            "BEARER",
            "bEaReR"
    })
    void acceptsCaseInsensitiveBearerScheme(String scheme) {

        var request = requestWithAuthorization(
                scheme + " " + TOKEN
        );

        assertThat(resolver.resolve(request))
                .isEqualTo(TOKEN);
    }

    @Test
    void acceptsBase64UrlCharacters() {

        String token = "ab_-12.cd_-34.ef_-56";

        var request = requestWithAuthorization(
                "Bearer " + token
        );

        assertThat(resolver.resolve(request))
                .isEqualTo(token);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "Bearer",
            "Bearer ",
            "Bearer  aaa.bbb.ccc",
            "Bearer\taaa.bbb.ccc",
            " Bearer aaa.bbb.ccc",
            "Bearer aaa.bbb.ccc ",
            "Bearer aaa.bbb",
            "Bearer aaa.bbb.",
            "Bearer .bbb.ccc",
            "Bearer aaa..ccc",
            "Bearer aaa.bbb.ccc.ddd",
            "Bearer aaa.bbb.ccc=",
            "Bearer aaa.b+b.ccc",
            "Bearer aaa.b/b.ccc",
            "Bearer aaa.bbb.ccc, Bearer aaa.bbb.ccc",
            "Bearer aaa.bbb.ccc,Bearer aaa.bbb.ccc",
            "Basic dGVzdDp0ZXN0",
            "Digest some-credential",
            "aaa.bbb.ccc"
    })
    void rejectsMalformedAuthorizationHeader(
            String authorization
    ) {

        assertRejected(
                requestWithAuthorization(authorization)
        );
    }

    @Test
    void rejectsDuplicateIdenticalAuthorizationHeaders() {

        var request = requestWithAuthorization(
                "Bearer " + TOKEN
        );

        request.addHeader(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + TOKEN
        );

        assertRejected(request);
    }

    @Test
    void rejectsMultipleDifferentBearerCredentials() {

        var request = requestWithAuthorization(
                "Bearer " + TOKEN
        );

        request.addHeader(
                HttpHeaders.AUTHORIZATION,
                "Bearer ddd.eee.fff"
        );

        assertRejected(request);
    }

    @Test
    void rejectsMultipleHeadersWithDifferentSchemes() {

        var request = requestWithAuthorization(
                "Bearer " + TOKEN
        );

        request.addHeader(
                HttpHeaders.AUTHORIZATION,
                "Basic dGVzdDp0ZXN0"
        );

        assertRejected(request);
    }

    @Test
    void acceptsStructuralTokenAtMaximumAllowedLength() {

        String token = "a".repeat(4092) + ".b.c";

        assertThat(token).hasSize(4096);

        assertThat(resolver.resolve(
                requestWithAuthorization("Bearer " + token)
        )).isEqualTo(token);
    }

    @Test
    void rejectsTokenBeyondMaximumAllowedLength() {

        String token = "a".repeat(4093) + ".b.c";

        assertThat(token).hasSize(4097);

        assertRejected(
                requestWithAuthorization("Bearer " + token)
        );
    }

    @Test
    void doesNotResolveTokenFromQueryParameter() {

        var request = new MockHttpServletRequest();

        request.setMethod("GET");
        request.setQueryString("access_token=" + TOKEN);
        request.addParameter("access_token", TOKEN);

        assertThat(resolver.resolve(request)).isNull();
    }

    @Test
    void doesNotResolveTokenFromFormParameter() {

        var request = new MockHttpServletRequest();

        request.setMethod("POST");
        request.setContentType(
                "application/x-www-form-urlencoded"
        );
        request.addParameter("access_token", TOKEN);

        assertThat(resolver.resolve(request)).isNull();
    }

    @Test
    void doesNotResolveTokenFromCookies() {

        var request = new MockHttpServletRequest();

        request.setCookies(
                new Cookie("access_token", TOKEN),
                new Cookie("refresh_token", TOKEN)
        );

        assertThat(resolver.resolve(request)).isNull();
    }

    @Test
    void doesNotResolveTokenFromAlternativeHeader() {

        var request = new MockHttpServletRequest();

        request.addHeader(
                "X-Access-Token",
                TOKEN
        );

        assertThat(resolver.resolve(request)).isNull();
    }

    @Test
    void onlyAuthorizationHeaderSuppliesBearerCredential() {

        var request = requestWithAuthorization(
                "Bearer " + TOKEN
        );

        request.addParameter(
                "access_token",
                "ddd.eee.fff"
        );

        request.setCookies(
                new Cookie(
                        "access_token",
                        "ggg.hhh.iii"
                )
        );

        assertThat(resolver.resolve(request))
                .isEqualTo(TOKEN);
    }

    private static MockHttpServletRequest
    requestWithAuthorization(String authorization) {

        var request = new MockHttpServletRequest();

        request.addHeader(
                HttpHeaders.AUTHORIZATION,
                authorization
        );

        return request;
    }

    private void assertRejected(
            MockHttpServletRequest request
    ) {

        assertThatThrownBy(() ->
                resolver.resolve(request)
        ).isInstanceOfSatisfying(
                OAuth2AuthenticationException.class,
                exception -> {

                    assertThat(exception.getError()
                            .getErrorCode())
                            .isEqualTo("invalid_token");

                    assertThat(exception.getMessage())
                            .isEqualTo(
                                    "Invalid bearer credential"
                            );

                    assertThat(exception.getCause()).isNull();
                }
        );
    }
}
