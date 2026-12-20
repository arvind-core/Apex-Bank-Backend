package com.apexbank.modules.auth.api.login;

import com.apexbank.shared.security.AuthHttpActivation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.assertThat;

class LoginHttpActivationTest {
    @ParameterizedTest
    @ValueSource(strings = {"login.enabled", "otp.enabled", "jwt.enabled", "login.http-enabled"})
    void eachFoundationAndExplicitHttpSwitchIsRequired(String property) {
        var environment = configured("test");
        environment.setProperty("apexbank.auth." + property, "false");
        assertThat(AuthHttpActivation.login(environment)).isFalse();
    }

    @Test
    void mixedProductionProfileAndForwardedConnectionsDisablePublicLogin() {
        assertThat(AuthHttpActivation.login(configured("local", "prod"))).isFalse();
        assertThat(AuthHttpActivation.login(configured("other"))).isFalse();
        assertThat(AuthHttpActivation.login(configured("local")
                .withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    }

    @Test
    void registrationAndLoginAreIndependentlyActivated() {
        var environment = configured("local");
        assertThat(AuthHttpActivation.login(environment)).isTrue();
        assertThat(AuthHttpActivation.registration(environment)).isFalse();
        environment.setProperty("apexbank.auth.otp.http-enabled", "true");
        environment.setProperty("apexbank.auth.login.http-enabled", "false");
        assertThat(AuthHttpActivation.login(environment)).isFalse();
        assertThat(AuthHttpActivation.registration(environment)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"otp.enabled", "jwt.enabled", "login.enabled", "session.enabled",
            "login.employee-otp.enabled", "employee-security.enabled", "employee-security.http-enabled"})
    void eachEmployeeFoundationAndExplicitOptInIsRequired(String property) {
        var environment = employeeConfigured("test");
        assertThat(AuthHttpActivation.employee(environment)).isTrue();
        environment.setProperty("apexbank.auth." + property, "false");
        assertThat(AuthHttpActivation.employee(environment)).isFalse();
    }

    @Test
    void onlyDirectLocalAndTestProfilesMayExposeEmployeeRoutes() {
        assertThat(AuthHttpActivation.employee(employeeConfigured("local"))).isTrue();
        assertThat(AuthHttpActivation.employee(employeeConfigured("prod"))).isFalse();
        assertThat(AuthHttpActivation.employee(employeeConfigured("test", "prod"))).isFalse();
        assertThat(AuthHttpActivation.employee(employeeConfigured("local")
                .withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    }

    @Test
    void employeeOptInDoesNotDependOnCustomerHttpFeatures() {
        var environment = employeeConfigured("test")
                .withProperty("apexbank.auth.login.http-enabled", "false");
        assertThat(AuthHttpActivation.employee(environment)).isTrue();
        assertThat(AuthHttpActivation.login(environment)).isFalse();
        assertThat(AuthHttpActivation.session(environment)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"otp.enabled", "jwt.enabled", "login.enabled", "session.enabled",
            "login.employee-otp.enabled", "employee-security.enabled", "employee-security.http-enabled",
            "employee-recovery.http-enabled"})
    void employeeRecoveryRequiresItsOwnOptInAndEveryEmployeeDependency(String property) {
        var environment = employeeConfigured("test");
        assertThat(AuthHttpActivation.employeeRecovery(environment)).isFalse();
        environment.setProperty("apexbank.auth.employee-recovery.http-enabled", "true");
        assertThat(AuthHttpActivation.employeeRecovery(environment)).isTrue();
        environment.setProperty("apexbank.auth." + property, "false");
        assertThat(AuthHttpActivation.employeeRecovery(environment)).isFalse();
    }

    @Test
    void employeeRecoveryRequiresDirectNonProductionEnvironment() {
        String flag = "apexbank.auth.employee-recovery.http-enabled";
        assertThat(AuthHttpActivation.employeeRecovery(employeeConfigured("local").withProperty(flag, "true"))).isTrue();
        assertThat(AuthHttpActivation.employeeRecovery(employeeConfigured("test", "prod")
                .withProperty(flag, "true"))).isFalse();
        assertThat(AuthHttpActivation.employeeRecovery(employeeConfigured("local").withProperty(flag, "true")
                .withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"apexbank.auth.otp.enabled", "apexbank.auth.jwt.enabled", "apexbank.auth.login.enabled",
            "apexbank.auth.session.enabled", "apexbank.auth.login.employee-otp.enabled",
            "apexbank.auth.employee-security.enabled", "apexbank.auth.employee-security.http-enabled",
            "apexbank.auth.manager-reactivation.http-enabled", "apexbank.organization.http-enabled"})
    void managerReactivationRequiresItsOwnOptInAndEmployeeAndOrganizationDependencies(String property) {
        var environment = employeeConfigured("test").withProperty("apexbank.organization.http-enabled", "true");
        assertThat(AuthHttpActivation.managerReactivation(environment)).isFalse();
        environment.setProperty("apexbank.auth.manager-reactivation.http-enabled", "true");
        assertThat(AuthHttpActivation.managerReactivation(environment)).isTrue();
        environment.setProperty(property, "false");
        assertThat(AuthHttpActivation.managerReactivation(environment)).isFalse();
    }

    @Test
    void managerReactivationDisallowsMixedProductionAndForwarding() {
        String flag = "apexbank.auth.manager-reactivation.http-enabled";
        String organization = "apexbank.organization.http-enabled";
        assertThat(AuthHttpActivation.managerReactivation(employeeConfigured("local").withProperty(flag, "true")
                .withProperty(organization, "true"))).isTrue();
        assertThat(AuthHttpActivation.managerReactivation(employeeConfigured("test", "prod").withProperty(flag, "true")
                .withProperty(organization, "true"))).isFalse();
        assertThat(AuthHttpActivation.managerReactivation(employeeConfigured("test").withProperty(flag, "true")
                .withProperty(organization, "true").withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    }

    private static MockEnvironment employeeConfigured(String... profiles) {
        return configured(profiles)
                .withProperty("apexbank.auth.session.enabled", "true")
                .withProperty("apexbank.auth.login.employee-otp.enabled", "true")
                .withProperty("apexbank.auth.employee-security.enabled", "true")
                .withProperty("apexbank.auth.employee-security.http-enabled", "true");
    }

    private static MockEnvironment configured(String... profiles) {
        var environment = new MockEnvironment()
                .withProperty("apexbank.auth.login.enabled", "true")
                .withProperty("apexbank.auth.otp.enabled", "true")
                .withProperty("apexbank.auth.jwt.enabled", "true")
                .withProperty("apexbank.auth.login.http-enabled", "true")
                .withProperty("server.forward-headers-strategy", "none");
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
