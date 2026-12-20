package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.logging.TraceIdFilter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.Enumeration;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
class AuthHttpBoundaryConfig implements WebMvcConfigurer {

    private static final List<String> SINGLE_VALUE_HEADERS =
            List.of(
                    "Idempotency-Key",
                    TraceIdFilter.TRACE_ID_HEADER,
                    HttpHeaders.AUTHORIZATION,
                    HttpHeaders.CONTENT_TYPE,
                    HttpHeaders.CONTENT_LENGTH
            );

    @Override
    public void addInterceptors(
            InterceptorRegistry registry
    ) {

        registry.addInterceptor(new HeaderInterceptor())
                .addPathPatterns(
                        "/api/v1/auth/refresh",
                        "/api/v1/auth/logout",
                        "/api/v1/auth/forgot-user-id",
                        "/api/v1/auth/forgot-password",
                        "/api/v1/auth/login",
                        "/api/v1/auth/verify-second-factor",
                        "/api/v1/auth/employee/**",
                        "/api/v1/admin/managers",
                        "/api/v1/admin/managers/{managerId}/activation",
                        "/api/v1/admin/admins",
                        "/api/v1/admin/employees/{employeeId}/invitation/reissue",
                        "/api/v1/admin/employee-provisioning/step-up",
                        "/api/v1/admin/employee-provisioning/step-up/**",
                        "/api/v1/auth/register",
                        "/api/v1/auth/verify-registration",
                        "/api/v1/auth/challenges/{challengeId}/verify",
                        "/api/v1/auth/challenges/{challengeId}/resend",
                        "/api/v1/customers/me/email/change",
                        "/api/v1/customers/me/email"
                );
    }

    private static final class HeaderInterceptor
            implements HandlerInterceptor {

        @Override
        public boolean preHandle(
                HttpServletRequest request,
                HttpServletResponse response,
                Object handler
        ) {

            if (!"POST".equals(request.getMethod()) && !"PUT".equals(request.getMethod())) {
                return true;
            }

            response.setHeader(
                    HttpHeaders.CACHE_CONTROL,
                    "no-store"
            );

            for (String header : SINGLE_VALUE_HEADERS) {

                requireUnambiguousHeader(
                        request,
                        header
                );
            }

            // Defense in depth. Actual HTTP message framing
            // remains the responsibility of the server.
            if (request.getHeader(HttpHeaders.CONTENT_LENGTH) != null
                    && request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {

                throw ambiguousHeaders();
            }

            return true;
        }

        private static void requireUnambiguousHeader(
                HttpServletRequest request,
                String header
        ) {

            Enumeration<String> values =
                    request.getHeaders(header);

            if (values == null || !values.hasMoreElements()) {
                return;
            }

            String value = values.nextElement();

            if (values.hasMoreElements()
                    || value == null
                    || value.indexOf(',') >= 0) {

                throw ambiguousHeaders();
            }
        }

        private static ApexBankException ambiguousHeaders() {

            return new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "Request contains ambiguous HTTP headers."
            );
        }
    }
}
