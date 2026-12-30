package com.apexbank.shared.security;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

@Slf4j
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
            Environment environment,
            ObjectProvider<JwtDecoder> jwtDecoders,
            ObjectProvider<JwtAuthenticationConverter> jwtConverters
    ) throws Exception {

        boolean production = environment.matchesProfiles("prod");
        boolean ingressEnabled = ProductionIngress.enabled(environment);
        if (ingressEnabled) {
            http.addFilterAfter(new ProductionIngress(environment, accessDeniedHandler),
                    org.springframework.security.web.header.HeaderWriterFilter.class);
        }
        boolean registrationHttpEnabled =
                AuthHttpActivation.registration(environment);
        boolean passwordChangeHttpEnabled = AuthHttpActivation.passwordChange(environment);
        boolean recoveryHttpEnabled = AuthHttpActivation.recovery(environment);
        boolean loginHttpEnabled = AuthHttpActivation.login(environment);
        boolean employeeHttpEnabled = AuthHttpActivation.employee(environment);
        boolean sessionHttpEnabled = AuthHttpActivation.session(environment);
        boolean customerProfileHttpEnabled = AuthHttpActivation.customerProfile(environment);
        boolean telegramHttpEnabled = AuthHttpActivation.customerTelegram(environment);
        boolean emailChangeHttpEnabled = AuthHttpActivation.customerEmailChange(environment);
        boolean centralLedgerHttpEnabled = AuthHttpActivation.centralLedger(environment);
        boolean organizationHttpEnabled = AuthHttpActivation.organization(environment);
        boolean customerAccountsHttpEnabled = AuthHttpActivation.customerAccounts(environment);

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

                    if (production) {
                        auth.requestMatchers(HttpMethod.GET, "/actuator/health/liveness").permitAll();
                        if (!ingressEnabled) {
                            // Preserve standard 401/403 handling even when individual switches are on.
                            auth.anyRequest().denyAll();
                            return;
                        }
                        auth.requestMatchers("/actuator/**").denyAll();
                    } else {
                        auth.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                        auth.requestMatchers("/actuator/**").hasRole("ADMIN");
                    }

                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/account-types", "/api/v1/branches",
                                "/api/v1/accounts", "/api/v1/accounts/{accountId}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/accounts").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers("/api/v1/account-types", "/api/v1/branches", "/api/v1/accounts",
                            "/api/v1/accounts/{accountId}").denyAll();

                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/transfers/verify-recipient",
                                "/api/v1/transfers/account-ifsc", "/api/v1/transfers/own-account",
                                "/api/v1/transfers/account-ifsc/quote", "/api/v1/transfers/own-account/quote").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/transactions", "/api/v1/transactions/{reference}",
                                "/api/v1/accounts/{accountId}/transactions").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/transfers/upi", "/api/v1/transfers/phone",
                                "/api/v1/transfers/challenges/{challengeId}/verify",
                                "/api/v1/transfers/upi/quote", "/api/v1/transfers/phone/quote").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers("/api/v1/transfers/**", "/api/v1/transactions/**",
                            "/api/v1/accounts/{accountId}/transactions").denyAll();

                    String moneyRequests = "/api/v1/money-requests";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, moneyRequests, moneyRequests + "/{id}/decline",
                                moneyRequests + "/{id}/cancel").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, moneyRequests, moneyRequests + "/{id}").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, moneyRequests + "/{id}/accept", moneyRequests + "/{id}/accept/quote",
                                moneyRequests + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(moneyRequests, moneyRequests + "/**").denyAll();

                    String loanProducts = "/api/v1/loan-products";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, loanProducts, loanProducts + "/{productId}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, loanProducts + "/{productId}/emi-preview").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(loanProducts, loanProducts + "/**").denyAll();

                    String loanApplications = "/api/v1/loan-applications";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, loanApplications, loanApplications + "/{applicationId}")
                                .hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, loanApplications, loanApplications + "/{applicationId}/cancellation",
                                loanApplications + "/{applicationId}/offer-acceptance")
                                .hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, loanApplications + "/disbursement-account-challenges",
                                loanApplications + "/disbursement-account-challenges/{challengeId}/verify",
                                loanApplications + "/{applicationId}/disbursement-account/challenges",
                                loanApplications + "/{applicationId}/disbursement-account/challenges/{challengeId}/verify",
                                loanApplications + "/{applicationId}/offer-acceptance/challenges",
                                loanApplications + "/{applicationId}/offer-acceptance/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PUT, loanApplications + "/{applicationId}/disbursement-account")
                                .hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(loanApplications, loanApplications + "/**").denyAll();

                    String loanReview = "/api/v1/manager/branches/{branchId}/loan-applications";
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, loanReview, loanReview + "/{applicationId}").hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, loanReview + "/{applicationId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(loanReview, loanReview + "/**").denyAll();

                    String loans = "/api/v1/loans";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, loans, loans + "/{loanId}", loans + "/{loanId}/summary",
                                loans + "/{loanId}/emis", loans + "/{loanId}/emis/{emiId}",
                                loans + "/{loanId}/payments", loans + "/{loanId}/early-closure-quote").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        String loanMandate = loans + "/{loanId}/emi-payment-account";
                        auth.requestMatchers(HttpMethod.PUT, loanMandate).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, loanMandate + "/challenges",
                                loanMandate + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                        String emiPayment = loans + "/{loanId}/emi-payments";
                        auth.requestMatchers(HttpMethod.POST, emiPayment, emiPayment + "/challenges",
                                emiPayment + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                        String loanClosure = loans + "/{loanId}/early-closure";
                        auth.requestMatchers(HttpMethod.POST, loanClosure, loanClosure + "/challenges",
                                loanClosure + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(loans, loans + "/**").denyAll();

                    String adminLoanProducts = "/api/v1/admin/loan-products";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, adminLoanProducts, adminLoanProducts + "/{productId}").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.POST, adminLoanProducts).hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.PATCH, adminLoanProducts + "/{productId}").hasRole("ADMIN");
                    }
                    auth.requestMatchers(adminLoanProducts, adminLoanProducts + "/**").denyAll();

                    String creditApplications = "/api/v1/credit-card-applications";
                    String creditReview = "/api/v1/manager/branches/{branchId}/credit-card-applications";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, creditApplications, creditApplications + "/{applicationId}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, creditApplications).hasRole("CUSTOMER");
                    }
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, creditReview, creditReview + "/{applicationId}").hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, creditReview + "/{applicationId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(creditApplications, creditApplications + "/**",
                            creditReview, creditReview + "/**").denyAll();

                    for (String cards : List.of("/api/v1/debit-cards", "/api/v1/credit-cards")) {
                        if (AuthHttpActivation.cardNumberReveal(environment)) {
                            auth.requestMatchers(HttpMethod.POST, cards + "/{cardId}/number-reveal",
                                    cards + "/{cardId}/number-reveal/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                        }
                        if (AuthHttpActivation.cardCvvReveal(environment)) {
                            auth.requestMatchers(HttpMethod.POST, cards + "/{cardId}/cvv-reveal",
                                    cards + "/{cardId}/cvv-reveal/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                        }
                    }

                    String creditCards = "/api/v1/credit-cards";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, creditCards, creditCards + "/{cardId}",
                                creditCards + "/{cardId}/transactions", creditCards + "/{cardId}/limit-requests",
                                creditCards + "/{cardId}/limit-requests/{requestId}", creditCards + "/{cardId}/payments",
                                creditCards + "/{cardId}/automatic-payment-account", creditCards + "/{cardId}/billing-cycles",
                                creditCards + "/{cardId}/billing-cycles/{cycleId}", creditCards + "/{cardId}/rewards",
                                creditCards + "/{cardId}/rewards/history").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, creditCards + "/{cardId}/activate",
                                creditCards + "/{cardId}/purchases", creditCards + "/{cardId}/payments",
                                creditCards + "/{cardId}/rewards/redemptions", creditCards + "/{cardId}/closure").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, creditCards + "/{cardId}/block", creditCards + "/{cardId}/unblock",
                                creditCards + "/{cardId}/challenges/{action}/{challengeId}/verify",
                                creditCards + "/{cardId}/limit-requests", creditCards + "/{cardId}/credit-balance-settlements").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PUT, creditCards + "/{cardId}/pin",
                                creditCards + "/{cardId}/automatic-payment-account").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PATCH, creditCards + "/{cardId}/controls").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(creditCards, creditCards + "/**").denyAll();

                    String managerCreditLimits = "/api/v1/manager/branches/{branchId}/card-limit-requests";
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, managerCreditLimits, managerCreditLimits + "/{requestId}").hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, managerCreditLimits + "/{requestId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerCreditLimits, managerCreditLimits + "/**").denyAll();

                    String debitCards = "/api/v1/debit-cards";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, debitCards, debitCards + "/{cardId}",
                                debitCards + "/{cardId}/transactions").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, debitCards, debitCards + "/{cardId}/activate",
                                debitCards + "/{cardId}/block", debitCards + "/{cardId}/unblock",
                                debitCards + "/{cardId}/limit-requests", debitCards + "/{cardId}/replacement",
                                debitCards + "/{cardId}/purchases").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PATCH, debitCards + "/{cardId}/controls").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST,
                                debitCards + "/{cardId}/activation-challenges/{challengeId}/verify",
                                debitCards + "/{cardId}/pin-challenges/{challengeId}/verify",
                                debitCards + "/{cardId}/servicing-challenges/{operation}/{challengeId}/verify").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PUT, debitCards + "/{cardId}/pin").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(debitCards, debitCards + "/**").denyAll();

                    String scheduledPayments = "/api/v1/scheduled-payments";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, scheduledPayments, scheduledPayments + "/{id}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, scheduledPayments + "/{id}").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, scheduledPayments, scheduledPayments + "/quote",
                                scheduledPayments + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(scheduledPayments, scheduledPayments + "/**").denyAll();

                    String savedRecipients = "/api/v1/beneficiaries";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, savedRecipients, savedRecipients + "/verify-recipient").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, savedRecipients, savedRecipients + "/{id}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PATCH, savedRecipients + "/{id}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, savedRecipients + "/{id}").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, savedRecipients + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(savedRecipients, savedRecipients + "/**").denyAll();

                    String[] customerLifecycle = {"/api/v1/accounts/{accountId}/suspend",
                            "/api/v1/accounts/{accountId}/reactivate", "/api/v1/accounts/{accountId}/lifecycle-verification",
                            "/api/v1/accounts/{accountId}/lifecycle-verification/{challengeId}/verify"};
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        auth.requestMatchers(HttpMethod.POST, customerLifecycle).hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(customerLifecycle).denyAll();

                    String[] managerLifecycle = {"/api/v1/manager/branches/{branchId}/accounts/{accountId}/suspension",
                            "/api/v1/manager/branches/{branchId}/accounts/{accountId}/reactivation"};
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, managerLifecycle).hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerLifecycle).denyAll();

                    String customerClosures = "/api/v1/account-closure-requests";
                    String managerClosures = "/api/v1/manager/branches/{branchId}/account-closure-requests";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, customerClosures).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, customerClosures, customerClosures + "/{requestId}")
                                .hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, customerClosures + "/{requestId}").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(customerClosures, customerClosures + "/**").denyAll();
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, managerClosures, managerClosures + "/{requestId}").hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, managerClosures + "/{requestId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerClosures, managerClosures + "/**").denyAll();

                    String branchTransfers = "/api/v1/branch-transfer-requests";
                    String branchTransferReviews = "/api/v1/manager/branches/{branchId}/branch-transfer-requests";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, branchTransfers).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, branchTransfers, branchTransfers + "/{requestId}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, branchTransfers + "/{requestId}").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(branchTransfers, branchTransfers + "/**").denyAll();
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, branchTransferReviews, branchTransferReviews + "/{requestId}")
                                .hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, branchTransferReviews + "/{requestId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(branchTransferReviews, branchTransferReviews + "/**").denyAll();

                    String managerProfileReviews = "/api/v1/manager/branches/{branchId}/profile-change-requests";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, managerProfileReviews, managerProfileReviews + "/{requestId}")
                                .hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, managerProfileReviews + "/{requestId}/approval").hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerProfileReviews, managerProfileReviews + "/**").denyAll();

                    String managerCardLimits = "/api/v1/manager/branches/{branchId}/debit-card-limit-requests";
                    if (customerAccountsHttpEnabled && organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, managerCardLimits, managerCardLimits + "/{requestId}")
                                .hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.POST, managerCardLimits + "/{requestId}/decision").hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerCardLimits, managerCardLimits + "/**").denyAll();

                    for (String route : new String[]{"work-queue", "financial-position", "dashboard"}) {
                        String path = "/api/v1/manager/branches/{branchId}/" + route;
                        if (organizationHttpEnabled) {
                            auth.requestMatchers(HttpMethod.GET, path).hasRole("MANAGER");
                        }
                        auth.requestMatchers(path, path + "/**").denyAll();
                    }

                    String managerCustomers = "/api/v1/manager/branches/{branchId}/customers";
                    String customerActivity = "/api/v1/manager/branches/{branchId}/customer-activity";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, customerActivity, managerCustomers, managerCustomers + "/{customerId}",
                                managerCustomers + "/{customerId}/accounts").hasRole("MANAGER");
                    }
                    auth.requestMatchers(managerCustomers, managerCustomers + "/**", customerActivity, customerActivity + "/**").denyAll();

                    String managerFunding = "/api/v1/manager/branches/{branchId}/funding-requests";
                    String adminFunding = "/api/v1/admin/funding-requests";
                    String branchMovements = "/api/v1/manager/branches/{branchId}/financial-movements";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, managerFunding).hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.GET, branchMovements).hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.GET, managerFunding, managerFunding + "/{requestId}").hasRole("MANAGER");
                        auth.requestMatchers(HttpMethod.GET, adminFunding, adminFunding + "/{requestId}").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.POST, adminFunding + "/{requestId}/decision").hasRole("ADMIN");
                    }
                    auth.requestMatchers(managerFunding, managerFunding + "/**", adminFunding, adminFunding + "/**",
                            branchMovements, branchMovements + "/**").denyAll();

                    if (centralLedgerHttpEnabled) {
                        String ledger = "/api/v1/admin/ledger/central";
                        auth.requestMatchers(HttpMethod.GET, ledger + "/position", ledger + "/movements").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.POST, ledger + "/injections").hasRole("ADMIN");
                    } else {
                        auth.requestMatchers("/api/v1/admin/ledger/central/**").denyAll();
                    }
                    String adminAudit = "/api/v1/admin/audit-logs";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, adminAudit,
                                adminAudit + "/{auditLogId:[0-9a-fA-F-]+}",
                                adminAudit + "/exports/{exportId:[0-9a-fA-F-]+}",
                                adminAudit + "/exports/{exportId:[0-9a-fA-F-]+}/download").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.POST, adminAudit + "/export").hasRole("ADMIN");
                    }
                    auth.requestMatchers(adminAudit, adminAudit + "/**").denyAll();

                    String adminConfiguration = "/api/v1/admin/configuration";
                    if (organizationHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, adminConfiguration + "/categories",
                                adminConfiguration + "/categories/{category}/settings",
                                adminConfiguration + "/settings/{settingKey}", adminConfiguration + "/history").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.PATCH, adminConfiguration + "/settings/{settingKey}").hasRole("ADMIN");
                    }
                    auth.requestMatchers(adminConfiguration, adminConfiguration + "/**").denyAll();

                    if (organizationHttpEnabled) {
                        String branches = "/api/v1/admin/branches";
                        String branch = branches + "/{branchId}";
                        String managers = "/api/v1/admin/managers";
                        String manager = managers + "/{managerId}";
                        auth.requestMatchers(HttpMethod.GET, branches, branch, branch + "/manager",
                                branch + "/manager-assignments", branch + "/decommission/{operationId}",
                                managers, manager, manager + "/branches").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.POST, branches, branch + "/manager",
                                branch + "/decommission", manager + "/deactivation").hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.PATCH, branch).hasRole("ADMIN");
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/manager/branches").hasRole("MANAGER");
                    } else {
                        auth.requestMatchers("/api/v1/admin/branches/{branchId}/decommission",
                                "/api/v1/admin/branches/{branchId}/decommission/**").denyAll();
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/admin/branches",
                                "/api/v1/admin/branches/{branchId}/manager",
                                "/api/v1/admin/managers/{managerId}/deactivation").denyAll();
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/admin/branches", "/api/v1/admin/branches/{branchId}",
                                "/api/v1/admin/branches/{branchId}/manager",
                                "/api/v1/admin/branches/{branchId}/manager-assignments", "/api/v1/admin/managers",
                                "/api/v1/admin/managers/{managerId}", "/api/v1/admin/managers/{managerId}/branches",
                                "/api/v1/manager/branches").denyAll();
                        auth.requestMatchers(HttpMethod.PATCH, "/api/v1/admin/branches/{branchId}").denyAll();
                    }
                    if (employeeHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/admin/employee-provisioning/step-up",
                                "/api/v1/admin/employee-provisioning/step-up/{challengeId}/verify",
                                "/api/v1/admin/employee-provisioning/step-up/{challengeId}/resend").hasRole("ADMIN");
                    }
                    auth.requestMatchers("/api/v1/admin/employee-provisioning/step-up",
                            "/api/v1/admin/employee-provisioning/step-up/**").denyAll();
                    if (employeeHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/admin/managers", "/api/v1/admin/admins",
                                "/api/v1/admin/employees/{employeeId}/invitation/reissue")
                                .hasRole("ADMIN");
                    } else {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/admin/managers", "/api/v1/admin/admins",
                                "/api/v1/admin/employees/{employeeId}/invitation/reissue").denyAll();
                    }
                    String managerActivation = "/api/v1/admin/managers/{managerId}/activation";
                    if (AuthHttpActivation.managerReactivation(environment)) {
                        auth.requestMatchers(HttpMethod.POST, managerActivation).hasRole("ADMIN");
                    }
                    auth.requestMatchers(managerActivation, managerActivation + "/**").denyAll();
                    String adminDashboard = "/api/v1/admin/dashboard";
                    if (AuthHttpActivation.adminFinancialDashboard(environment)) {
                        auth.requestMatchers(HttpMethod.GET, adminDashboard + "/financial-summary",
                                adminDashboard + "/financial-activity",
                                adminDashboard + "/branches/{branchId}/financial").hasRole("ADMIN");
                    }
                    auth.requestMatchers(adminDashboard, adminDashboard + "/**").denyAll();
                    if (!production) {
                        auth.requestMatchers("/api/v1/admin/**").hasRole("ADMIN");
                        auth.requestMatchers("/api/v1/manager/**").hasRole("MANAGER");
                    }

                    String statements = "/api/v1/statements";
                    if (AuthHttpActivation.statements(environment)) {
                        auth.requestMatchers(HttpMethod.GET, statements, statements + "/{statementRequestId}",
                                statements + "/{statementRequestId}/file").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, statements, statements + "/{statementRequestId}/resend")
                                .hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(statements, statements + "/**").denyAll();

                    String notifications = "/api/v1/notifications";
                    if (AuthHttpActivation.notifications(environment)) {
                        auth.requestMatchers(HttpMethod.GET, notifications, notifications + "/{notificationId}")
                                .hasAnyRole("CUSTOMER", "MANAGER", "ADMIN");
                        auth.requestMatchers(HttpMethod.POST, notifications + "/read-all", notifications + "/{notificationId}/read")
                                .hasAnyRole("CUSTOMER", "MANAGER", "ADMIN");
                    }
                    auth.requestMatchers(notifications, notifications + "/**").denyAll();

                    String pendingRequests = "/api/v1/customers/me/pending-requests";
                    String dashboard = "/api/v1/customers/me/dashboard";
                    if (AuthHttpActivation.customerDashboard(environment)) {
                        auth.requestMatchers(HttpMethod.GET, pendingRequests, dashboard).hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(pendingRequests, pendingRequests + "/**", dashboard, dashboard + "/**").denyAll();

                    String profileChanges = "/api/v1/customer-profile-change-requests";
                    if (customerProfileHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, profileChanges).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, profileChanges + "/{requestId}").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, profileChanges + "/{requestId}").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(profileChanges, profileChanges + "/**").denyAll();

                    if (customerProfileHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/customers/me", "/api/v1/customers/me/preferences")
                                .hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PATCH, "/api/v1/customers/me", "/api/v1/customers/me/preferences")
                                .hasRole("CUSTOMER");
                    } else {
                        auth.requestMatchers("/api/v1/customers/me", "/api/v1/customers/me/preferences").denyAll();
                    }

                    String profilePhoto = "/api/v1/customers/me/profile-photo";
                    String photoViews = "/api/v1/customer-profile-photos";
                    if (customerProfileHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, profilePhoto).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PUT, profilePhoto).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, profilePhoto).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.GET, photoViews + "/view/{token}").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(profilePhoto, profilePhoto + "/**", photoViews, photoViews + "/**").denyAll();

                    if (emailChangeHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/customers/me/email/change").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.PUT, "/api/v1/customers/me/email").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers("/api/v1/customers/me/email/change", "/api/v1/customers/me/email").denyAll();

                    String telegramLink = "/api/v1/customers/me/telegram-link";
                    if (telegramHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, telegramLink, telegramLink + "/verify",
                                telegramLink + "/unlink").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(telegramLink, telegramLink + "/**").denyAll();

                    String mobileChange = "/api/v1/customers/me/mobile-number/change";
                    if (AuthHttpActivation.customerMobileNumberChange(environment)) {
                        auth.requestMatchers(HttpMethod.POST, mobileChange, mobileChange + "/challenges",
                                mobileChange + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(mobileChange, mobileChange + "/**").denyAll();

                    String defaultPhoneUpi = "/api/v1/customers/me/default-upi";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.PATCH, defaultPhoneUpi).hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(defaultPhoneUpi, defaultPhoneUpi + "/**").denyAll();

                    String upis = "/api/v1/upis";
                    String accountUpis = "/api/v1/accounts/{accountId}/upis";
                    if (customerAccountsHttpEnabled) {
                        auth.requestMatchers(HttpMethod.GET, upis).hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, accountUpis, upis + "/{upiId}/set-primary").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.DELETE, upis + "/{upiId}").hasRole("CUSTOMER");
                    }
                    if (AuthHttpActivation.customerAccountVerification(environment)) {
                        String pin = upis + "/pin";
                        auth.requestMatchers(HttpMethod.GET, pin + "/status").hasRole("CUSTOMER");
                        auth.requestMatchers(HttpMethod.POST, pin + "/setup", pin + "/change", pin + "/reset",
                                pin + "/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    auth.requestMatchers(upis, upis + "/**", accountUpis).denyAll();

                    if (!production) {
                        auth.requestMatchers("/api/v1/customers/**").hasRole("CUSTOMER");
                    }

                    if (registrationHttpEnabled) {

                        auth.requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/auth/register",
                                "/api/v1/auth/verify-registration"
                        ).permitAll();
                    }

                    if (loginHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/login", "/api/v1/auth/verify-second-factor").permitAll();
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/auth/me").authenticated();
                    }
                    if (employeeHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/employee/login",
                                "/api/v1/auth/employee/verify-second-factor", "/api/v1/auth/employee/challenges/{challengeId}/resend",
                                "/api/v1/auth/employee/refresh", "/api/v1/auth/employee/logout",
                                "/api/v1/auth/employee/accept-invitation").permitAll();
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/employee/change-password",
                                "/api/v1/auth/employee/change-password/{challengeId}/verify").hasAnyRole("MANAGER", "ADMIN");
                        if (!loginHttpEnabled) {
                            auth.requestMatchers(HttpMethod.GET, "/api/v1/auth/me").hasAnyRole("MANAGER", "ADMIN");
                        }
                    }
                    if (AuthHttpActivation.employeeRecovery(environment)) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/employee/forgot-user-id",
                                "/api/v1/auth/employee/forgot-password",
                                "/api/v1/auth/employee/recovery/challenges/{challengeId}/resend",
                                "/api/v1/auth/employee/recovery/verify", "/api/v1/auth/employee/reset-password").permitAll();
                    }
                    auth.requestMatchers("/api/v1/auth/employee/**").denyAll();
                    if (recoveryHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/forgot-user-id",
                                "/api/v1/auth/forgot-password", "/api/v1/auth/reset-password").permitAll();
                    }
                    if (passwordChangeHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/auth/change-password").hasRole("CUSTOMER");
                    }
                    if (registrationHttpEnabled || recoveryHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/challenges/{challengeId}/verify").permitAll();
                    } else if (passwordChangeHttpEnabled || emailChangeHttpEnabled || telegramHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/challenges/{challengeId}/verify").hasRole("CUSTOMER");
                    }
                    if (loginHttpEnabled || registrationHttpEnabled || recoveryHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/challenges/{challengeId}/resend").permitAll();
                    } else if (emailChangeHttpEnabled || telegramHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/challenges/{challengeId}/resend").hasRole("CUSTOMER");
                    }

                    if (sessionHttpEnabled) {
                        auth.requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/refresh", "/api/v1/auth/logout").permitAll();
                    }

                    // Deny disabled authentication endpoints,
                    // unsupported HTTP methods and all other
                    // challenge operations.
                    auth.requestMatchers(
                            "/api/v1/auth/register",
                            "/api/v1/auth/verify-registration",
                            "/api/v1/auth/challenges/**"
                    ).denyAll();

                    auth.requestMatchers("/api/v1/auth/login", "/api/v1/auth/verify-second-factor",
                            "/api/v1/auth/me", "/api/v1/auth/refresh", "/api/v1/auth/logout").denyAll();

                    auth.requestMatchers("/api/v1/auth/forgot-user-id", "/api/v1/auth/forgot-password",
                            "/api/v1/auth/reset-password", "/api/v1/auth/change-password").denyAll();

                    if (production) {
                        auth.anyRequest().denyAll();
                    } else {
                        auth.anyRequest().authenticated();
                    }
                });

        boolean jwtEnabled = isJwtEnabled(environment);

        if (jwtEnabled) {

            configureJwtAuthentication(
                    http,
                    jwtDecoders.getObject(),
                    jwtConverters.getObject()
            );
        }

        SecurityFilterChain filterChain = http.build();

        if (jwtEnabled) {

            log.atInfo()
                    .addKeyValue(
                            "event",
                            "JWT_AUTHENTICATION_ENABLED"
                    )
                    .addKeyValue(
                            "operation",
                            "SECURITY_CONFIGURATION"
                    )
                    .addKeyValue(
                            "outcome",
                            "SUCCEEDED"
                    )
                    .log("JWT bearer authentication enabled");
        }

        return filterChain;
    }

    private void configureJwtAuthentication(
            HttpSecurity http,
            JwtDecoder jwtDecoder,
            JwtAuthenticationConverter jwtConverter
    ) throws Exception {

        JwtAuthenticationProvider provider = new JwtAuthenticationProvider(jwtDecoder);

        provider.setJwtAuthenticationConverter(
                jwtConverter
        );

        ProviderManager authenticationManager = new ProviderManager(provider);

        AuthenticationManager guardedManager =
                authentication -> {

                    Authentication current =
                            SecurityContextHolder
                                    .getContext()
                                    .getAuthentication();

                    if (current != null
                            && current.isAuthenticated()) {

                        log.atWarn()
                                .addKeyValue(
                                        "event",
                                        "JWT_BEARER_CREDENTIAL_REJECTED"
                                )
                                .addKeyValue(
                                        "operation",
                                        "JWT_AUTHENTICATION"
                                )
                                .addKeyValue(
                                        "outcome",
                                        "REJECTED"
                                )
                                .addKeyValue(
                                        "reason",
                                        "EXISTING_AUTHENTICATION"
                                )
                                .log(
                                        "Conflicting authentication rejected"
                                );

                        throw new BadCredentialsException(
                                "Invalid authentication context"
                        );
                    }

                    return authenticationManager.authenticate(
                            authentication
                    );
                };

        BearerTokenAuthenticationConverter bearerConverter =
                new BearerTokenAuthenticationConverter();

        bearerConverter.setBearerTokenResolver(
                new StrictBearerTokenResolver()
        );

        bearerConverter.setAuthenticationDetailsSource(
                request -> null
        );

        BearerTokenAuthenticationFilter bearerFilter =
                new BearerTokenAuthenticationFilter(
                        guardedManager,
                        bearerConverter
                );

        RequestAttributeSecurityContextRepository
                contextRepository =
                new RequestAttributeSecurityContextRepository();

        bearerFilter.setSecurityContextRepository(
                contextRepository
        );

        bearerFilter.setAuthenticationEntryPoint(
                (request, response, exception) -> {

                    response.setHeader(
                            HttpHeaders.WWW_AUTHENTICATE,
                            "Bearer error=\"invalid_token\""
                    );

                    authenticationEntryPoint.commence(
                            request,
                            response,
                            exception
                    );
                }
        );

        http.securityContext(context ->
                context.securityContextRepository(
                        contextRepository
                )
        );

        http.exceptionHandling(exceptions ->
                exceptions.authenticationEntryPoint(
                        (request, response, exception) -> {

                            response.setHeader(
                                    HttpHeaders.WWW_AUTHENTICATE,
                                    "Bearer"
                            );

                            authenticationEntryPoint.commence(
                                    request,
                                    response,
                                    exception
                            );
                        }
                )
        );

        http.addFilter(bearerFilter);
    }

    private static boolean isJwtEnabled(
            Environment environment
    ) {

        return "true".equalsIgnoreCase(
                environment.getProperty(
                        "apexbank.auth.jwt.enabled"
                )
        );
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
