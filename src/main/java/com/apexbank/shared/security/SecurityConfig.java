package com.apexbank.shared.security;

import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final ApiAuthenticationEntryPoint authenticationEntryPoint;
    private final ApiAccessDeniedHandler accessDeniedHandler;

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            Environment environment
    ) throws Exception {

        boolean registrationHttpEnabled =
                isRegistrationHttpEnabled(environment);

        http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS
                        )
                )
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                )
                .authorizeHttpRequests(auth -> {

                    auth.requestMatchers(
                            "/actuator/health",
                            "/actuator/health/**"
                    ).permitAll();

                    auth.requestMatchers(
                            "/actuator/**"
                    ).hasRole("ADMIN");

                    auth.requestMatchers(
                            "/api/v1/admin/**"
                    ).hasRole("ADMIN");

                    auth.requestMatchers(
                            "/api/v1/manager/**"
                    ).hasRole("MANAGER");

                    auth.requestMatchers(
                            "/api/v1/customers/**"
                    ).hasRole("CUSTOMER");

                    if (registrationHttpEnabled) {

                        auth.requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/auth/register",
                                "/api/v1/auth/verify-registration",
                                "/api/v1/auth/challenges/{challengeId}/verify",
                                "/api/v1/auth/challenges/{challengeId}/resend"
                        ).permitAll();
                    }

                    // Deny disabled registration endpoints,
                    // unsupported HTTP methods and all other
                    // challenge operations.
                    auth.requestMatchers(
                            "/api/v1/auth/register",
                            "/api/v1/auth/verify-registration",
                            "/api/v1/auth/challenges/**"
                    ).denyAll();

                    auth.anyRequest().authenticated();
                });

        return http.build();
    }

    private static boolean isRegistrationHttpEnabled(
            Environment environment
    ) {

        boolean otpEnabled =
                "true".equalsIgnoreCase(
                        environment.getProperty(
                                "apexbank.auth.otp.enabled"
                        )
                );

        boolean httpEnabled =
                "true".equalsIgnoreCase(
                        environment.getProperty(
                                "apexbank.auth.otp.http-enabled"
                        )
                );

        boolean directConnectionEnvironment =
                environment.acceptsProfiles(
                        Profiles.of(
                                "local & !prod",
                                "test & !prod"
                        )
                );

        boolean forwardingDisabled =
                "none".equalsIgnoreCase(
                        environment.getProperty(
                                "server.forward-headers-strategy"
                        )
                );

        return otpEnabled
                && httpEnabled
                && directConnectionEnvironment
                && forwardingDisabled;
    }

    @Bean
    public UserDetailsService userDetailsService() {

        return username -> {

            throw new UsernameNotFoundException(
                    "User lookup is handled by the authentication module."
            );
        };
    }
}
