package com.apexbank.shared.security;

import com.apexbank.shared.logging.TraceIdFilter;
import java.security.SecureRandom;
import java.util.HexFormat;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Always use the installed Spring Security chain. For binary fixtures add ingress before the test chain. */
public final class ProductionHttpFixture {
    public static final String ORIGIN = "https://bank.example";
    public static final String TOKEN = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));

    private ProductionHttpFixture() {}

    static MockEnvironment environment() {
        var env = new MockEnvironment().withProperty("apexbank.production.enabled", "true")
                .withProperty("server.forward-headers-strategy", "none")
                .withProperty("apexbank.production.http-enabled", "true")
                .withProperty("APEX_INGRESS_TOKEN", TOKEN).withProperty("APEX_PUBLIC_ORIGIN", ORIGIN);
        env.setActiveProfiles("prod");
        return env;
    }

    public static MockMvc proxy(MockMvc local) throws Exception {
        return build(local, true);
    }

    public static MockMvc gateway(MockMvc local) throws Exception {
        return build(local, false);
    }

    private static MockMvc build(MockMvc local, boolean trusted) throws Exception {
        var context = local.getDispatcherServlet().getWebApplicationContext();
        var builder = MockMvcBuilders.webAppContextSetup(context);
        builder.addFilters(context.getBean(TraceIdFilter.class));
        if (!context.getEnvironment().matchesProfiles("prod")) {
            builder.addFilters(new ProductionIngress(environment(), context.getBean(ApiAccessDeniedHandler.class)));
        }
        builder.addFilters(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter.class));
        if (trusted) {
            builder.defaultRequest(get("/").header("X-Apex-Ingress-Token", TOKEN)
                    .header("X-Apex-Client-IP", "192.0.2.16"));
        }
        return builder.build();
    }
}
