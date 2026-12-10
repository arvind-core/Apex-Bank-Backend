package com.apexbank.modules.auth.infrastructure.security.jwt;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

@TestConfiguration(proxyBeanMethods = false)
@Import(JwtCryptoConfig.class)
public class JwtTestConfiguration {

    public static final String ACCESS_KEY =
            JwtTestSupport.ACCESS_KEY;

    public static final String REFRESH_KEY =
            JwtTestSupport.REFRESH_KEY;
}
