package com.apexbank.modules.loan.api;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.application.scheduled.LoanCollectionRequested;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.LoanTestConfiguration;
import com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.TestClock;
import com.apexbank.modules.loan.application.LoanServicing;
import com.apexbank.modules.loan.application.LoanCollection;
import com.apexbank.modules.loan.application.LoanServicing.Mode;
import com.apexbank.modules.loan.application.LoanServicing.Payment;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.modules.trustscore.application.scoring.RecordStatementTrustScore;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory.LoanOutcome;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.organization.application.decommission.BranchDecommissionExecution;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.as;
import static com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.organization.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.customer.profile.http-enabled=true",
        "server.forward-headers-strategy=none",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.rate-limit.issue-ip.max-requests=200",
        "apexbank.auth.otp.rate-limit.verify-ip.max-requests=200",
        "apexbank.upi.bank-suffix=loan-servicing.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, LoanTestConfiguration.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoanServicingHttpIntegrationTest extends DebitCardFixtures {
    private static final String APPLICATIONS = "/api/v1/loan-applications";
    private static final String CODE = "381446";

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TestClock clock;
    @Autowired private LoanServicing servicing;
    @Autowired private LoanCollection collection;
    @Autowired private PostgreSQLContainer postgres;
    @Autowired private BranchDecommissioning decommission;
    @Autowired private BranchDecommissionExecution decommissioning;
    @Autowired private InjectCentralFunds centralFunds;
    @Autowired private ReadFinancialDashboard financialDashboard;
    @Autowired private TrustScoreInitializationService scores;
    @MockitoSpyBean private SecureRandomOtpGenerator generator;
    @MockitoSpyBean private AuditRecorder audit;
    @MockitoSpyBean private RecordStatementTrustScore scoring;

    @DynamicPropertySource
    static void localIntegrations(DynamicPropertyRegistry properties) {
        LoanApplicationHttpIntegrationTest.localIntegrations(properties);
    }

    @BeforeAll
    void fundServicingFixtures() {
        centralFunds.inject(admin, key(), new BigDecimal("15000.00"), "Loan servicing integration fixtures");
    }

    @BeforeEach
    void prepare() {
        clock.set(jdbc.sql("""
                SELECT greatest(timestamptz '2028-01-01 20:00:00+00', max(updated_at))
                FROM ledger_account
                """).query(OffsetDateTime.class).single().toInstant().plusSeconds(1));
        jdbc.sql("UPDATE bank_configuration SET initial_trust_score = 50, account_closure_request_validity_hours = 24 WHERE id = 1")
                .update();
        doReturn(CODE).when(generator).generate(6);
    }

    @Test
    void dashboardShowsTheIndiaDateBoundaryAndDropsASettledInstallment() throws Exception {
        var fixture = originateWithOverdueFee(7);
        var due = firstDueDate(fixture.loan());
        moveTo(due, 23, 59);
        var before = dashboard(fixture.owner());
        var loan = before.path("activeLoans").get(0);
        var first = loan.path("nextInstallment");
        String emiPath = first.path("detailPath").asString();
        assertThat(first.path("dueDate").asString()).isEqualTo(due.toString());
        assertThat(first.path("amount").decimalValue()).isEqualByComparingTo("100.00");
        assertThat(loan.path("outstandingPrincipal").decimalValue()).isEqualByComparingTo("1200.00");
        assertThat(loan.path("due").path("overdueAmount").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(before.path("nearestDues").get(0)).isEqualTo(first);
        mvc.perform(get(emiPath).with(as(fixture.owner()))).andExpect(status().isOk());
        mvc.perform(get(emiPath).with(as(customer()))).andExpect(status().isNotFound());

        moveTo(due.plusDays(1), 0, 0);
        var after = dashboard(fixture.owner());
        var overdue = after.path("nearestDues").get(0);
        assertThat(overdue.path("detailPath").asString()).isEqualTo(emiPath);
        assertThat(overdue.path("overdue").asBoolean()).isTrue();
        assertThat(overdue.path("amount").decimalValue()).isEqualByComparingTo("107.00");
        assertThat(after.path("dueTotals").path("loans").path("overdueAmount").decimalValue()).isEqualByComparingTo("107.00");
        assertThat(after.path("dueTotals").path("loans").path("nonOverdueAmount").decimalValue()).isEqualByComparingTo("1100.00");
        assertThat(after.path("activeLoans").get(0).path("nextInstallment").path("detailPath").asString()).isNotEqualTo(emiPath);

        var payment = new Payment(fixture.account(), Mode.DUE, null);
        String key = key();
        var proof = provePayment(fixture.owner(), fixture.loan(), payment, key);
        assertThat(servicing.pay(fixture.owner(), fixture.loan(), payment, key, proof).totalPaid()).isEqualByComparingTo("107.00");
        var settled = dashboard(fixture.owner());
        assertThat(settled.path("activeLoans").get(0).path("outstandingPrincipal").decimalValue()).isEqualByComparingTo("1100.00");
        assertThat(settled.path("dueTotals").path("loans").path("overdueAmount").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(settled.path("nearestDues").get(0).path("detailPath").asString()).isNotEqualTo(emiPath);
    }

    private tools.jackson.databind.JsonNode dashboard(Actor owner) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/customers/me/dashboard").with(as(owner)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    void exactCrossBranchFundsPostOnceWhileOnePaisaShortLeavesOnlyAFailedEvent() throws Exception {
        var fixture = originate();
        UUID loan = fixture.loan();
        var owner = fixture.owner();
        UUID source = currentAccount(owner, "100.00");
        UUID shortSource = currentAccount(customer(), "99.99");
        UUID sourceBranch = accountBranch(source);
        assertThat(sourceBranch).isNotEqualTo(fixture.branch());
        var shortFixture = originate();
        UUID shortLoan = shortFixture.loan();
        UUID ownedShortSource = currentAccount(shortFixture.owner(), "99.99");
        clock.set(firstDue(loan));
        var shortRequest = new Payment(ownedShortSource, Mode.DUE, null);
        String shortKey = key();
        UUID shortProof = provePayment(shortFixture.owner(), shortLoan, shortRequest, shortKey);
        assertThatThrownBy(() -> servicing.pay(shortFixture.owner(), shortLoan, shortRequest, shortKey, shortProof))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("cannot cover");
        UUID declined = jdbc.sql("SELECT financial_transaction_id FROM loan_payment WHERE loan_id = :loan")
                .param("loan", shortLoan).query(UUID.class).single();
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.expectAuditEmail(jdbc, "LOAN_PAYMENT_DECLINED", NotificationType.LOAN_PAYMENT_FAILED,
                declined, shortFixture.owner().userId());
        assertThatThrownBy(() -> servicing.pay(shortFixture.owner(), shortLoan, shortRequest, shortKey, shortProof))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("cannot cover");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        NotificationAssertions.expectAuditEmail(jdbc, "LOAN_PAYMENT_DECLINED", NotificationType.LOAN_PAYMENT_FAILED,
                declined, shortFixture.owner().userId());
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_PAYMENT_SUCCEEDED, declined);
        assertThat(accountBalance(ownedShortSource)).isEqualByComparingTo("99.99");
        assertThat(jdbc.sql("""
                SELECT f.status = 'FAILED' AND NOT EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = f.id)
                FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id WHERE p.loan_id = :loan
                """).param("loan", shortLoan).query(Boolean.class).single()).isTrue();
        assertThat(financialDashboard.branch(admin, shortFixture.branch(), new Dates(null, null))
                .activity().loanRepayments().count()).isZero();
        assertThat(activity(new Dates(null, null), Type.LOAN_PAYMENT, shortFixture.branch(), Status.FAILED).items())
                .singleElement().satisfies(item -> assertThat(item.amount()).isEqualByComparingTo("100.00"));

        var request = new Payment(source, Mode.DUE, null);
        String key = key();
        UUID proof = provePayment(owner, loan, request, key);
        var result = servicing.pay(owner, loan, request, key, proof);
        assertThat(result.totalPaid()).isEqualByComparingTo("100.00");
        assertThat(result.loanOutstandingPrincipal()).isEqualByComparingTo("1100.00");
        assertThat(result.paidEmis()).hasSize(1);
        assertThat(accountBalance(source)).isEqualByComparingTo("0.00");
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("100.00");
        assertThat(financialDashboard.branch(admin, fixture.branch(), new Dates(null, null))
                .activity().loanRepayments().amount()).isEqualByComparingTo("100.00");
        assertThat(activity(new Dates(null, null), Type.LOAN_PAYMENT, sourceBranch, Status.SUCCESS).items())
                .filteredOn(item -> item.transactionReference().equals(result.paymentReference()))
                .singleElement().satisfies(item -> {
                    assertThat(item.branchIds()).containsExactlyInAnyOrder(sourceBranch, fixture.branch());
                    assertThat(item.servicingBranchId()).isEqualTo(fixture.branch());
                });
        assertThat(financialDashboard.branch(admin, sourceBranch, new Dates(null, null)).movements())
                .anySatisfy(m -> {
                    assertThat(m.transactionType().name()).isEqualTo("LOAN_PAYMENT");
                    assertThat(m.positionType().name()).isEqualTo("CUSTOMER_DEPOSIT_POSITION");
                    assertThat(m.direction().name()).isEqualTo("DECREASE");
                });
        assertThat(proofStatus(proof)).isEqualTo("CONSUMED");
        assertThat(servicing.pay(owner, loan, request, key, null)).isEqualTo(result);
        assertThatThrownBy(() -> servicing.pay(owner, loan, new Payment(fixture.account(), Mode.DUE, null), key, proof))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("different");
        assertThatThrownBy(() -> provePayment(owner, loan, new Payment(shortSource, Mode.ADVANCE, 1), key()))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("Account not found");
        assertLoanBalances(loan);

        String path = "/api/v1/loans/" + loan + "/payments";
        mvc.perform(get(path).with(as(owner)).param("pageSize", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].paymentReference").value(result.paymentReference()))
                .andExpect(jsonPath("$.content[0].installments[0]").value(result.paidEmis().getFirst().toString()));
        mvc.perform(get(path).with(as(shortFixture.owner()))).andExpect(status().isNotFound());
        mvc.perform(get(path).with(as(branchManager))).andExpect(status().isForbidden());
        String history = "/api/v1/transactions";
        mvc.perform(get(history).with(as(branchManager))).andExpect(status().isForbidden());
        mvc.perform(get(history)).andExpect(status().isUnauthorized());
        mvc.perform(get(history).with(as(owner)).param("accountId", source.toString())
                        .param("transactionType", "LOAN_PAYMENT").param("direction", "OUTGOING")
                        .param("transferMethod", "LOAN_EMI_DUE").param("status", "SUCCESS"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].transactionReference").value(result.paymentReference()))
                .andExpect(jsonPath("$.items[0].accountEffects[0].direction").value("DEBIT"));
        mvc.perform(get(history).with(as(shortFixture.owner())).param("transactionType", "LOAN_PAYMENT")
                        .param("transferMethod", "LOAN_EMI_DUE").param("status", "FAILED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].accountEffects.length()").value(0));
        mvc.perform(get(history).with(as(owner)).param("transactionType", "LOAN_PAYMENT")
                        .param("transferMethod", "LOAN_EMI_ADVANCE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        assertMandateAndClosureSerialize(fixture, source);
        clock.set(clock.instant().plus(Duration.ofDays(2)));
        assertThatThrownBy(() -> provePayment(owner, loan, new Payment(source, Mode.ADVANCE, 1), key))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("finalized loan operation");
    }

    private void assertMandateAndClosureSerialize(Fixture fixture, UUID source) throws Exception {
        var owner = fixture.owner();
        String mandate = "/api/v1/loans/" + fixture.loan() + "/emi-payment-account";
        String mandateKey = key();
        var selection = json.createObjectNode().put("accountId", source.toString());
        UUID mandateProof = proveChange(owner, mandate, selection, mandateKey);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var replacement = executor.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return mvc.perform(change(owner, mandate, selection, mandateKey, mandateProof)).andReturn().getResponse().getStatus();
            });
            var closure = executor.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                return mvc.perform(send(owner, "/api/v1/account-closure-requests", selection, key())).andReturn().getResponse().getStatus();
            });
            int replacementStatus = replacement.get(10, TimeUnit.SECONDS);
            int closureStatus = closure.get(10, TimeUnit.SECONDS);
            assertThat(List.of(replacementStatus, closureStatus)).isIn(List.of(200, 409), List.of(409, 201));
            assertThat(proofStatus(mandateProof)).isEqualTo(replacementStatus == 200 ? "CONSUMED" : "VERIFIED");
        }
    }

    @Test
    void pendingAccountClosureBlocksMandateWhenLoanClockIsAhead() throws Exception {
        centralFunds.inject(admin, key(), new BigDecimal("1200.00"), "Fund the closure and mandate regression fixture");
        var fixture = originate();
        var owner = fixture.owner();
        UUID source = zeroBalanceAccount(owner, AccountType.CURRENT);
        Instant databaseTime = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
        Instant laterTime = databaseTime.isAfter(clock.instant()) ? databaseTime : clock.instant();
        clock.set(laterTime.plus(Duration.ofDays(2)));
        String mandate = "/api/v1/loans/" + fixture.loan() + "/emi-payment-account";
        var selection = json.createObjectNode().put("accountId", source.toString());
        String mandateKey = key();
        UUID proof = proveChange(owner, mandate, selection, mandateKey);

        var closure = mvc.perform(send(owner, "/api/v1/account-closure-requests", selection, key()))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var validTill = Instant.parse(json.readTree(closure.getContentAsString()).path("validTill").asString());
        assertThat(validTill).isBefore(clock.instant());

        mvc.perform(change(owner, mandate, selection, mandateKey, proof)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PAYMENT_ACCOUNT"));
        assertThat(proofStatus(proof)).isEqualTo("VERIFIED");
        assertThat(jdbc.sql("SELECT emi_payment_account_id FROM loan WHERE id = :loan")
                .param("loan", fixture.loan()).query(UUID.class).single()).isEqualTo(fixture.account());
    }

    @Test
    void failedAuditRollsBackProofDebitAndAllocations() throws Exception {
        var fixture = originate();
        var owner = fixture.owner();
        UUID loan = fixture.loan();
        clock.set(firstDue(loan));
        assertThatThrownBy(() -> provePayment(owner, loan, new Payment(fixture.account(), Mode.ADVANCE, 2), key()))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("no arrears");
        var payment = new Payment(fixture.account(), Mode.DUE, null);
        String key = key();
        UUID proof = provePayment(owner, loan, payment, key);
        var auditTarget = (AuditRecorder) AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("Injected loan payment audit failure")).doCallRealMethod().when(auditTarget)
                .recordActorEvent(eq(owner.userId()), eq(owner.role()), eq(fixture.branch()), eq("LOAN_PAYMENT_POSTED"),
                        eq("FINANCIAL_TRANSACTION"), anyString());
        assertThatThrownBy(() -> servicing.pay(owner, loan, payment, key, proof)).hasMessageContaining("Injected loan payment audit failure");
        assertThat(proofStatus(proof)).isEqualTo("VERIFIED");
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1220.00");
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("0.00");
        assertThat(jdbc.sql("SELECT count(*) FROM loan_payment WHERE loan_id = :id").param("id", loan).query(Long.class).single()).isZero();
        var receipt = servicing.pay(owner, loan, payment, key, proof);
        assertThat(receipt.status()).isEqualTo("SUCCESS");
        assertThatThrownBy(() -> jdbc.sql("UPDATE loan_payment_allocation SET charges = 1 WHERE installment_id = :id")
                .param("id", receipt.paidEmis().getFirst()).update()).hasStackTraceContaining("Financial history is immutable");
        assertLoanBalances(loan);
    }

    @Test
    void stalePaymentProofCannotAdvanceAfterConcurrentSettlementAndMandateDoesNotMoveBranch() throws Exception {
        var fixture = originate();
        UUID loan = fixture.loan();
        var owner = fixture.owner();
        UUID source = currentAccount(owner, "100.00");
        String path = "/api/v1/loans/" + loan;
        String mandate = path + "/emi-payment-account";
        String mandateKey = key();
        var selection = json.createObjectNode().put("accountId", source.toString());
        UUID mandateProof = proveChange(owner, mandate, selection, mandateKey);
        mvc.perform(change(owner, mandate, selection, mandateKey, mandateProof)).andExpect(result -> {
                    assertThat(result.getResolvedException()).isNull();
                }).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(source.toString()));
        mvc.perform(change(owner, mandate, selection, mandateKey, null)).andExpect(status().isOk());
        mvc.perform(get(path).with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.servicingBranchId").value(fixture.branch().toString()))
                .andExpect(jsonPath("$.loan.disbursementAccountId").value(fixture.account().toString()));
        assertThatThrownBy(() -> jdbc.sql("UPDATE account SET status = 'SUSPENDED', suspended_until = updated_at + interval '1 day' WHERE id = :id")
                .param("id", source).update()).hasStackTraceContaining("active loan needs an active EMI payment account");

        clock.set(firstDue(loan));
        var fromMandate = new Payment(source, Mode.DUE, null);
        var fromDestination = new Payment(fixture.account(), Mode.DUE, null);
        String key1 = key();
        String key2 = key();
        UUID proof1 = provePayment(owner, loan, fromMandate, key1);
        UUID proof2 = provePayment(owner, loan, fromDestination, key2);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> racePayment(start, owner, loan, fromMandate, key1, proof1));
            var two = executor.submit(() -> racePayment(start, owner, loan, fromDestination, key2, proof2));
            assertThat(List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("SUCCESS", "LOAN_NOT_PAYABLE");
        }
        assertThat(List.of(proofStatus(proof1), proofStatus(proof2))).containsExactlyInAnyOrder("CONSUMED", "VERIFIED");
        assertLoanBalances(loan);
        mvc.perform(send(owner, path + "/emi-payments", json.createObjectNode(), key())).andExpect(status().isBadRequest());
    }

    @Test
    void financialReportUsesPrincipalAndNetProceedsAndCountsOnePaymentAcrossTwoEmis() throws Exception {
        var fixture = originateWithTerms(0, 0, 0, new BigDecimal("2.5"));
        var dates = new Dates(null, null);
        var opening = financialDashboard.branch(admin, fixture.branch(), dates);
        var disbursement = opening.activity().loanDisbursements();
        assertThat(disbursement.count()).isOne();
        assertThat(disbursement.amount()).isEqualByComparingTo("1200.00");
        assertThat(disbursement.processingFees()).isEqualByComparingTo("30.00");
        assertThat(disbursement.creditedNetProceeds()).isEqualByComparingTo("1170.00");
        var disbursements = activity(dates, Type.LOAN_DISBURSEMENT, fixture.branch(), Status.SUCCESS);
        assertThat(disbursements.totalElements()).isEqualTo(disbursement.count());
        assertThat(disbursements.items()).singleElement()
                .satisfies(item -> assertThat(item.amount()).isEqualByComparingTo(disbursement.amount()));
        var bankDisbursed = financialDashboard.bank(admin, dates).activity().loanDisbursements();
        var bankDisbursements = activity(dates, Type.LOAN_DISBURSEMENT, null, Status.SUCCESS);
        assertThat(bankDisbursements.totalElements()).isEqualTo(bankDisbursed.count());
        assertThat(bankDisbursements.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(bankDisbursed.amount());
        assertThat(opening.positions().branchFunds()).isEqualByComparingTo("0.00");
        assertThat(opening.positions().customerDepositPosition()).isEqualByComparingTo("1190.00");
        var payment = new Payment(fixture.account(), Mode.ADVANCE, 2);
        String key = key();
        UUID proof = provePayment(fixture.owner(), fixture.loan(), payment, key);
        var receipt = servicing.pay(fixture.owner(), fixture.loan(), payment, key, proof);
        assertThat(receipt.paidEmis()).hasSize(2);
        assertPaymentHistory(fixture.owner(), fixture.account(), "LOAN_EMI_ADVANCE", receipt.paymentReference());
        var paid = financialDashboard.branch(admin, fixture.branch(), dates);
        var repayment = paid.activity().loanRepayments();
        assertThat(repayment.count()).isOne();
        assertThat(repayment.amount()).isEqualByComparingTo("200.00");
        assertThat(repayment.principal()).isEqualByComparingTo("200.00");
        assertThat(repayment.interest()).isEqualByComparingTo("0.00");
        assertThat(repayment.charges()).isEqualByComparingTo("0.00");
        var repayments = activity(dates, Type.LOAN_PAYMENT, fixture.branch(), Status.SUCCESS);
        assertThat(repayments.totalElements()).isEqualTo(repayment.count());
        assertThat(repayments.items()).singleElement()
                .satisfies(item -> assertThat(item.amount()).isEqualByComparingTo(repayment.amount()));
        var bankRepaid = financialDashboard.bank(admin, dates).activity().loanRepayments();
        var bankRepayments = activity(dates, Type.LOAN_PAYMENT, null, Status.SUCCESS);
        assertThat(bankRepayments.totalElements()).isEqualTo(bankRepaid.count());
        assertThat(bankRepayments.items().stream().map(item -> item.amount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(bankRepaid.amount());
        assertThat(repayment.earlyClosures().count()).isZero();
        assertThat(paid.positions().branchFunds()).isEqualByComparingTo("200.00");
        assertThat(paid.positions().customerDepositPosition()).isEqualByComparingTo("990.00");
    }

    @Test
    void advanceRequiresConsecutiveFutureRowsAndFinalAllocationClosesTheLoan() throws Exception {
        var fixture = originate();
        UUID loan = fixture.loan();
        var owner = fixture.owner();
        assertThatThrownBy(() -> new Payment(fixture.account(), Mode.DUE, 1)).isInstanceOf(ApexBankException.class);
        assertThatThrownBy(() -> new Payment(fixture.account(), Mode.ADVANCE, 0)).isInstanceOf(ApexBankException.class);
        assertThatThrownBy(() -> provePayment(owner, loan, new Payment(fixture.account(), Mode.ADVANCE, 13), key()))
                .isInstanceOf(ApexBankException.class);
        var request = new Payment(fixture.account(), Mode.ADVANCE, 12);
        String key = key();
        UUID proof = provePayment(owner, loan, request, key);
        var result = servicing.pay(owner, loan, request, key, proof);
        assertThat(result.paidEmis()).hasSize(12);
        assertThat(result.totalPaid()).isEqualByComparingTo("1200.00");
        assertThat(result.loanOutstandingPrincipal()).isEqualByComparingTo("0.00");
        mvc.perform(get("/api/v1/loans/" + loan + "/summary").with(as(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.status").value("CLOSED"))
                .andExpect(jsonPath("$.summary.installmentsRemaining").value(0));
        assertLoanBalances(loan);
        assertThat(servicing.pay(owner, loan, request, key, proof)).isEqualTo(result);
        assertThat(score(owner)).isEqualTo(64);
    }

    @Test
    void usesTheExactLocalDebitWindowAndScoresEachSuccessfulInstallmentOnce() throws Exception {
        var fixture = originate();
        LocalDate due = firstDueDate(fixture.loan());
        moveTo(due, 8, 59);
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("PENDING", "PENDING", "PENDING");
        moveTo(due, 9, 0);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> collectTogether(start));
            var second = executor.submit(() -> collectTogether(start));
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("PAID", "SATISFIED", "SATISFIED");
        NotificationAssertions.reconcile(notificationReconciliation, Source.FINANCIAL);
        UUID event = jdbc.sql("SELECT financial_transaction_id FROM loan_payment WHERE loan_id = :loan")
                .param("loan", fixture.loan()).query(UUID.class).single();
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_PAYMENT_SUCCEEDED, event, fixture.owner().userId());
        assertThat(score(fixture.owner())).isEqualTo(51);
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1120");
        assertLoanBalances(fixture.loan());
    }

    @Test
    void collectionWaitingForTheAccountRechecksItsDeadlineAndOnlyPaysInTheNextSlot() throws Exception {
        centralFunds.inject(admin, key(), new BigDecimal("1220.00"), "Fund the loan branch and savings account fixture");
        var fixture = originate();
        var slots = jdbc.sql("""
                SELECT s.opens_at, s.closes_at FROM loan_collection_slot s
                JOIN loan_emi e ON e.id = s.installment_id
                WHERE s.loan_id = :id AND e.installment_number = 1 ORDER BY s.slot
                """).param("id", fixture.loan()).query((row, index) -> new CollectionWindow(
                        row.getObject("opens_at", OffsetDateTime.class).toInstant(),
                        row.getObject("closes_at", OffsetDateTime.class).toInstant())).list();
        assertThat(slots).hasSize(3);
        BigDecimal before = accountBalance(fixture.account());
        clock.set(slots.getFirst().opens());
        var lockerData = new PGSimpleDataSource();
        lockerData.setUrl(postgres.getJdbcUrl());
        lockerData.setUser(postgres.getUsername());
        lockerData.setPassword(postgres.getPassword());

        try (var connection = lockerData.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            var locker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            locker.sql("SELECT id FROM account WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", fixture.account()).query(UUID.class).single();
            var waiting = pool.submit(this::runCollection);
            try {
                awaitCollectionLock(locker);
                clock.set(slots.getFirst().closes());
            } finally {
                connection.rollback();
            }
            waiting.get(8, TimeUnit.SECONDS);
        }

        assertThat(slotOutcomes(fixture.loan())).containsExactly("MISSED_WINDOW", "PENDING", "PENDING");
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo(before);
        assertThat(loanPaymentCount(fixture.loan())).isZero();
        clock.set(slots.get(1).opens());
        runCollection();
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("MISSED_WINDOW", "PAID", "SATISFIED");
        assertThat(loanPaymentCount(fixture.loan())).isOne();
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo(before.subtract(new BigDecimal("100.00")));
        assertLoanBalances(fixture.loan());
    }

    private static void awaitCollectionLock(JdbcClient locker) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
        while (System.nanoTime() < deadline) {
            if (locker.sql("""
                    SELECT EXISTS (
                        SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                    )
                    """).query(Boolean.class).single()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(15));
        }
        throw new AssertionError("PostgreSQL did not report collection waiting for the payment account");
    }

    private long loanPaymentCount(UUID loan) {
        return jdbc.sql("SELECT count(*) FROM loan_payment WHERE loan_id = :id")
                .param("id", loan).query(Long.class).single();
    }

    @Test
    void collectsAnExistingMandateFromItsNewAccountBranchAndKeepsLoanServicingAtTheOrigin() throws Exception {
        var fixture = originate();
        var incoming = actor(UserRole.MANAGER);
        UUID destination = createBranchFor(incoming);
        assertThat(moveApprovedAccount(fixture.owner(), fixture.account(), fixture.branch(), destination, incoming, clock::set)
                .status().name()).isEqualTo("COMPLETED");
        assertThat(jdbc.sql("""
                SELECT servicing_branch_id = :branch AND emi_payment_account_id = :account FROM loan WHERE id = :loan
                """).param("branch", fixture.branch()).param("account", fixture.account()).param("loan", fixture.loan())
                .query(Boolean.class).single()).isTrue();
        moveTo(firstDueDate(fixture.loan()), 9, 0);
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("PAID", "SATISFIED", "SATISFIED");
        assertThat(jdbc.sql("""
                SELECT source_branch_id = :source AND servicing_branch_id = :servicing
                FROM loan_payment WHERE loan_id = :loan
                """).param("source", destination).param("servicing", fixture.branch()).param("loan", fixture.loan())
                .query(Boolean.class).single()).isTrue();
        String reference = jdbc.sql("""
                SELECT f.transaction_reference FROM loan_payment p
                JOIN financial_transaction f ON f.id = p.financial_transaction_id
                WHERE p.loan_id = :loan
                """).param("loan", fixture.loan()).query(String.class).single();
        assertPaymentHistory(fixture.owner(), fixture.account(), "LOAN_EMI_AUTOMATIC", reference);
        assertLoanBalances(fixture.loan());
    }

    @Test
    void closingTheServicingBranchKeepsTheOutsideMandateAndFutureRepaymentUsesTheNewBranch() throws Exception {
        var fixture = originate();
        var owner = fixture.owner();
        UUID repaymentAccount = currentAccount(owner, "100.00");
        UUID repaymentBranch = accountBranch(repaymentAccount);
        UUID destination = createBranchFor(branchManager);
        UUID loan = fixture.loan();
        String path = "/api/v1/loans/" + loan;
        String mandate = path + "/emi-payment-account";
        String requestKey = key();
        var selection = json.createObjectNode().put("accountId", repaymentAccount.toString());
        UUID proof = proveChange(owner, mandate, selection, requestKey);
        mvc.perform(change(owner, mandate, selection, requestKey, proof)).andExpect(status().isOk());
        Instant due = firstDue(loan);
        var before = accountBalance(fixture.account());
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("0.00");

        var request = decommission.schedule(admin, fixture.branch(), destination, "Consolidate loan servicing", key());
        clock.set(request.scheduledAt());
        decommissioning.process(request.scheduledAt(), () -> 60_000);

        var complete = decommission.status(admin, fixture.branch(), request.operationId());
        assertThat(complete.status()).isEqualTo("COMPLETED");
        assertThat(complete.fundsReturnEventId()).isNull();
        assertThat(complete.depositRelocationEventId()).isNotNull();
        assertThat(accountBranch(fixture.account())).isEqualTo(destination);
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo(before);
        assertThat(accountBranch(repaymentAccount)).isEqualTo(repaymentBranch);
        assertThat(firstDue(loan)).isEqualTo(due);
        assertThat(jdbc.sql("""
                SELECT origination_branch_id = :original AND servicing_branch_id = :current
                    AND disbursement_account_id = :disbursed AND emi_payment_account_id = :mandate
                FROM loan WHERE id = :id
                """).param("original", fixture.branch()).param("current", destination)
                .param("disbursed", fixture.account()).param("mandate", repaymentAccount).param("id", loan)
                .query(Boolean.class).single()).isTrue();

        BigDecimal destinationFunds = branchFunds(destination);
        clock.set(due);
        runCollection();
        assertThat(branchFunds(destination)).isEqualByComparingTo(destinationFunds.add(new BigDecimal("100.00")));
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("0.00");
        assertLoanBalances(loan);
    }

    @Test
    void retriesOnlyWithinEachSlotAndManualCureCollectsTheFrozenFeeWithoutNewScore() throws Exception {
        var fixture = originateWithOverdueFee(10);
        UUID source = currentAccount(fixture.owner(), "99.99");
        String mandate = "/api/v1/loans/" + fixture.loan() + "/emi-payment-account";
        var selected = json.createObjectNode().put("accountId", source.toString());
        String mandateKey = key();
        UUID proof = proveChange(fixture.owner(), mandate, selected, mandateKey);
        mvc.perform(change(fixture.owner(), mandate, selected, mandateKey, proof)).andExpect(status().isOk());
        LocalDate due = firstDueDate(fixture.loan());
        moveTo(due, 9, 0);
        runCollection();
        assertThat(score(fixture.owner())).isEqualTo(50);
        moveTo(due.plusDays(1), 0, 0);
        runCollection();
        assertThat(score(fixture.owner())).isEqualTo(45);
        assertThat(slotOutcomes(fixture.loan())).containsExactly("INSUFFICIENT_FUNDS", "PENDING", "PENDING");
        moveTo(due.plusDays(1), 9, 0);
        runCollection();
        moveTo(due.plusDays(2), 9, 0);
        WakeFixture.dispatchDue(transactions, jdbc, clock, "LOAN_COLLECTION", this::runCollection);
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("INSUFFICIENT_FUNDS", "INSUFFICIENT_FUNDS", "INSUFFICIENT_FUNDS");
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        UUID installment = jdbc.sql("SELECT id FROM loan_emi WHERE loan_id = :loan ORDER BY due_date LIMIT 1")
                .param("loan", fixture.loan()).query(UUID.class).single();
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_PAYMENT_OVERDUE, installment, fixture.owner().userId());
        NotificationAssertions.expect(jdbc, NotificationType.LOAN_COLLECTION_FAILED, installment,
                fixture.owner().userId(), fixture.owner().userId(), fixture.owner().userId());
        assertThat(accountBalance(source)).isEqualByComparingTo("99.99");

        String key = key();
        String path = "/api/v1/loans/" + fixture.loan() + "/emi-payments";
        var request = json.createObjectNode().put("sourceAccountId", fixture.account().toString()).put("paymentMode", "DUE");
        UUID paymentProof = prove(fixture.owner(), path + "/challenges", request, key);
        mvc.perform(send(fixture.owner(), path, request.put("verificationChallengeId", paymentProof.toString()), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalPaid").value(110));
        runCollection();
        assertThat(score(fixture.owner())).isEqualTo(45);
        assertThat(accountBalance(source)).isEqualByComparingTo("99.99");
        assertLoanBalances(fixture.loan());
    }

    @Test
    void aLateInvocationRecordsMissedWindowsAndCannotPayPastAnOlderUnpaidInstallment() throws Exception {
        var fixture = originate();
        LocalDate due = firstDueDate(fixture.loan());
        LocalDate later = jdbc.sql("SELECT due_date FROM loan_emi WHERE loan_id = :loan AND installment_number = 2")
                .param("loan", fixture.loan()).query(LocalDate.class).single();
        moveTo(later, 9, 0);
        runCollection();
        assertThat(jdbc.sql("""
                SELECT s.outcome FROM loan_collection_slot s JOIN loan_emi e ON e.id = s.installment_id
                WHERE s.loan_id = :loan AND e.installment_number = 2 AND s.slot = 0
                """).param("loan", fixture.loan()).query(String.class).single()).isEqualTo("BLOCKED_BY_ARREARS");
        // Earlier fixtures can fill the expired-slot batch. Current slots still take priority.
        for (int pass = 0; pass < 10 && slotOutcomes(fixture.loan()).contains("PENDING"); pass++) {
            runCollection();
        }
        assertThat(slotOutcomes(fixture.loan())).containsExactly("MISSED_WINDOW", "MISSED_WINDOW", "MISSED_WINDOW");
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1220");
        assertThat(score(fixture.owner())).isEqualTo(45);
        assertThat(jdbc.sql("""
                SELECT effective_at FROM loan_emi_outcome WHERE loan_id = :loan
                """).param("loan", fixture.loan()).query(OffsetDateTime.class).single().toInstant())
                .isEqualTo(due.plusDays(1).atStartOfDay(Loan.BUSINESS_ZONE).toInstant());
    }

    @Test
    void earlyClosureRejectsStaleDatesAndRollsBackScoringBeforePostingOnce() throws Exception {
        var fixture = originateWithTerms(10, 12, 2);
        var owner = fixture.owner();
        UUID source = currentAccount(owner, "1500.00");
        LocalDate originated = jdbc.sql("SELECT origination_date FROM loan WHERE id = :loan").param("loan", fixture.loan())
                .query(LocalDate.class).single();
        moveTo(originated.plusDays(14), 12, 0);
        String quotePath = "/api/v1/loans/" + fixture.loan() + "/early-closure-quote";
        String path = "/api/v1/loans/" + fixture.loan() + "/early-closure";
        mvc.perform(get(quotePath).with(as(customer()))).andExpect(status().isNotFound());
        mvc.perform(get(quotePath).with(as(admin))).andExpect(status().isForbidden());
        var staleQuote = quote(owner, quotePath);
        assertThat(staleQuote.path("principal").decimalValue()).isEqualByComparingTo("1200");
        assertThat(staleQuote.path("closureFee").decimalValue()).isEqualByComparingTo("24.00");
        var staleRequest = closureRequest(source, staleQuote);
        String staleKey = key();
        UUID staleProof = prove(owner, path + "/challenges", staleRequest, staleKey);
        moveTo(originated.plusDays(15), 12, 0);
        mvc.perform(send(owner, path, staleRequest.put("verificationChallengeId", staleProof.toString()), staleKey))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_LOAN_QUOTE"));
        assertThat(proofStatus(staleProof)).isEqualTo("VERIFIED");
        assertThat(accountBalance(source)).isEqualByComparingTo("1500.00");

        var fresh = quote(owner, quotePath);
        var request = closureRequest(source, fresh);
        String key = key();
        UUID proof = prove(owner, path + "/challenges", request, key);
        var command = new LoanServicing.Closure(source, LocalDate.parse(fresh.path("asOf").asString()),
                fresh.path("servicingVersion").asLong());
        var scoreTarget = (RecordStatementTrustScore) AopTestUtils.getUltimateTargetObject(scoring);
        doThrow(new IllegalStateException("Injected payoff scoring failure")).doCallRealMethod().when(scoreTarget)
                .recordLoan(any(UUID.class), eq(fixture.loan()), eq(LoanOutcome.LOAN_PAID_OFF_CLEANLY), any(Instant.class));
        assertThatThrownBy(() -> servicing.close(owner, fixture.loan(), command, key, proof))
                .hasMessageContaining("Injected payoff scoring failure");
        assertThat(proofStatus(proof)).isEqualTo("VERIFIED");
        assertThat(accountBalance(source)).isEqualByComparingTo("1500.00");
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("0.00");
        assertThat(score(owner)).isEqualTo(50);
        assertThat(quote(owner, quotePath)).isEqualTo(fresh);

        BigDecimal total = fresh.path("amount").decimalValue();
        var posted = json.readTree(mvc.perform(send(owner, path, request.put("verificationChallengeId", proof.toString()), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCESS"))
                .andReturn().getResponse().getContentAsString());
        assertThat(posted.path("totalPaid").decimalValue()).isEqualByComparingTo(total);
        assertPaymentHistory(owner, source, "LOAN_EARLY_CLOSURE", posted.path("paymentReference").asString());
        assertThat(accountBalance(source)).isEqualByComparingTo(new BigDecimal("1500.00").subtract(total));
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo(total);
        var repayments = financialDashboard.branch(admin, fixture.branch(), new Dates(null, null)).activity().loanRepayments();
        assertThat(repayments.count()).isOne();
        assertThat(repayments.principal()).isEqualByComparingTo("1200.00");
        assertThat(repayments.charges()).isEqualByComparingTo("24.00");
        assertThat(repayments.interest()).isEqualByComparingTo(total.subtract(new BigDecimal("1224.00")));
        assertThat(repayments.amount()).isEqualByComparingTo(total);
        assertThat(repayments.earlyClosures().count()).isOne();
        assertThat(repayments.earlyClosures().amount()).isEqualByComparingTo(total);
        assertThat(score(owner)).isEqualTo(52);
        assertThat(proofStatus(proof)).isEqualTo("CONSUMED");
        assertThat(jdbc.sql("SELECT DISTINCT status FROM loan_emi WHERE loan_id = :loan").param("loan", fixture.loan())
                .query(String.class).list()).containsExactly("WAIVED");
        assertThat(json.readTree(mvc.perform(send(owner, path, request, key)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString())).isEqualTo(posted);
        mvc.perform(get(quotePath).with(as(owner))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LOAN_ALREADY_CLOSED"));
        assertThatThrownBy(() -> provePayment(owner, fixture.loan(), new Payment(source, Mode.DUE, null), key()))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("closed");
        moveTo(firstDueDate(fixture.loan()), 9, 0);
        runCollection();
        assertThat(accountBalance(source)).isEqualByComparingTo(new BigDecimal("1500.00").subtract(total));
        assertLoanBalances(fixture.loan());
    }

    @Test
    void earlyClosureRetainsArrearsAndOnlyWaivesUnearnedFutureInterest() throws Exception {
        var fixture = originateWithTerms(10, 12, 2);
        UUID source = currentAccount(fixture.owner(), "1500.00");
        moveTo(firstDueDate(fixture.loan()).plusDays(1), 0, 0);
        String loan = "/api/v1/loans/" + fixture.loan();
        var quote = quote(fixture.owner(), loan + "/early-closure-quote");
        assertThat(quote.path("overdueCharges").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(quote.path("earnedUnpaidInterest").decimalValue()).isGreaterThan(new BigDecimal("12.00"));
        String key = key();
        var request = closureRequest(source, quote);
        UUID proof = prove(fixture.owner(), loan + "/early-closure/challenges", request, key);
        mvc.perform(send(fixture.owner(), loan + "/early-closure", request.put("verificationChallengeId", proof.toString()), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.settlement.overdueCharges").value(10));
        mvc.perform(get(loan + "/emis").with(as(fixture.owner())).param("pageSize", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("EARLY_SETTLED"))
                .andExpect(jsonPath("$.content[0].lateCharge").value(10))
                .andExpect(jsonPath("$.content[1].status").value("WAIVED"));
        assertThat(score(fixture.owner())).isEqualTo(45);
        assertLoanBalances(fixture.loan());
    }

    @Test
    void earlyClosureAndAnAutomaticDebitCannotBothUseTheSameQuote() throws Exception {
        var fixture = originate();
        var owner = fixture.owner();
        String loanPath = "/api/v1/loans/" + fixture.loan();
        LocalDate due = firstDueDate(fixture.loan());
        moveTo(due, 8, 59);
        var quote = quote(owner, loanPath + "/early-closure-quote");
        var request = closureRequest(fixture.account(), quote);
        String key = key();
        UUID proof = prove(owner, loanPath + "/early-closure/challenges", request, key);
        var command = new LoanServicing.Closure(fixture.account(), due, quote.path("servicingVersion").asLong());
        moveTo(due, 9, 0);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var automatic = executor.submit(() -> collectTogether(start));
            var settlement = executor.submit(() -> {
                start.await(8, TimeUnit.SECONDS);
                try {
                    return servicing.close(owner, fixture.loan(), command, key, proof).status();
                } catch (ApexBankException failure) {
                    return failure.getErrorCode();
                }
            });
            String closure = settlement.get(10, TimeUnit.SECONDS);
            automatic.get(10, TimeUnit.SECONDS);
            assertThat(closure).isIn("SUCCESS", "STALE_LOAN_QUOTE");
            assertThat(accountBalance(fixture.account())).isEqualByComparingTo("SUCCESS".equals(closure) ? "20.00" : "1120.00");
            assertThat(proofStatus(proof)).isEqualTo("SUCCESS".equals(closure) ? "CONSUMED" : "VERIFIED");
        }
        assertThat(jdbc.sql("SELECT count(*) FROM loan_payment WHERE loan_id = :loan").param("loan", fixture.loan())
                .query(Long.class).single()).isOne();
        assertLoanBalances(fixture.loan());
    }

    @Test
    void anEarlierPaymentInvalidatesProofEvenWhenTheFollowingInstallmentIsOverdue() throws Exception {
        var fixture = originate();
        var owner = fixture.owner();
        LocalDate later = jdbc.sql("SELECT due_date FROM loan_emi WHERE loan_id = :loan AND installment_number = 2")
                .param("loan", fixture.loan()).query(LocalDate.class).single();
        moveTo(later.plusDays(1), 12, 0);
        var request = new Payment(fixture.account(), Mode.DUE, null);
        String firstKey = key();
        String staleKey = key();
        UUID firstProof = provePayment(owner, fixture.loan(), request, firstKey);
        UUID staleProof = provePayment(owner, fixture.loan(), request, staleKey);
        assertThat(servicing.pay(owner, fixture.loan(), request, firstKey, firstProof).status()).isEqualTo("SUCCESS");
        assertThatThrownBy(() -> servicing.pay(owner, fixture.loan(), request, staleKey, staleProof))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("STRONG_AUTHENTICATION_REQUIRED"));
        assertThat(proofStatus(staleProof)).isEqualTo("VERIFIED");
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1120.00");
        assertThat(score(owner)).isEqualTo(40);
    }

    private tools.jackson.databind.JsonNode quote(Actor owner, String path) throws Exception {
        return json.readTree(mvc.perform(get(path).with(as(owner))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private ObjectNode closureRequest(UUID source, tools.jackson.databind.JsonNode quote) {
        return json.createObjectNode().put("sourceAccountId", source.toString()).put("asOf", quote.path("asOf").asString())
                .put("servicingVersion", quote.path("servicingVersion").asLong());
    }

    private void assertPaymentHistory(Actor owner, UUID account, String method, String reference) throws Exception {
        mvc.perform(get("/api/v1/accounts/" + account + "/transactions").with(as(owner))
                        .param("transactionType", "LOAN_PAYMENT").param("transferMethod", method)
                        .param("direction", "OUTGOING").param("status", "SUCCESS"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].transactionReference").value(reference))
                .andExpect(jsonPath("$.items[0].transferMethod").value(method))
                .andExpect(jsonPath("$.items[0].accountEffects[0].accountId").value(account.toString()));
    }

    private void runCollection() {
        collection.process(new LoanCollectionRequested(() -> 120_000));
    }

    private Void collectTogether(CyclicBarrier start) throws Exception {
        start.await(8, TimeUnit.SECONDS);
        runCollection();
        return null;
    }

    private void moveTo(LocalDate day, int hour, int minute) {
        clock.set(day.atTime(hour, minute).atZone(Loan.BUSINESS_ZONE).toInstant());
    }

    private List<String> slotOutcomes(UUID loan) {
        return jdbc.sql("""
                SELECT coalesce(s.outcome, 'PENDING') FROM loan_collection_slot s JOIN loan_emi e ON e.id = s.installment_id
                WHERE s.loan_id = :loan AND e.installment_number = 1 ORDER BY s.slot
                """).param("loan", loan).query(String.class).list();
    }

    private int score(Actor owner) {
        return jdbc.sql("""
                SELECT s.current_score FROM trust_score s JOIN customer c ON c.id = s.customer_id WHERE c.user_account_id = :user
                """).param("user", owner.userId()).query(Integer.class).single();
    }

    private UUID currentAccount(Actor owner, String amount) {
        jdbc.sql("UPDATE bank_configuration SET initial_current_account_funding = :amount WHERE id = 1")
                .param("amount", new BigDecimal(amount)).update();
        try {
            return account(owner, AccountType.CURRENT, lendingBranch("200"));
        } finally {
            jdbc.sql("UPDATE bank_configuration SET initial_current_account_funding = 20 WHERE id = 1").update();
        }
    }

    private UUID accountBranch(UUID account) {
        return jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account).query(UUID.class).single();
    }

    private BigDecimal accountBalance(UUID account) {
        return jdbc.sql("SELECT balance FROM account WHERE id = :id").param("id", account).query(BigDecimal.class).single();
    }

    private UUID provePayment(Actor owner, UUID loan, Payment request, String key) {
        var challenge = servicing.startPayment(owner, loan, request, key, "127.0.0.1");
        return servicing.verifyPayment(owner, loan, request, key, challenge.challengeId(), CODE, "127.0.0.1").challengeId();
    }

    private String racePayment(CyclicBarrier start, Actor owner, UUID loan, Payment request, String key, UUID proof) throws Exception {
        start.await(8, TimeUnit.SECONDS);
        try {
            return servicing.pay(owner, loan, request, key, proof).status();
        } catch (ApexBankException exception) {
            return exception.getErrorCode();
        }
    }

    private void assertLoanBalances(UUID loan) {
        assertThat(jdbc.sql("""
                SELECT l.outstanding_principal = coalesce(sum(e.principal) FILTER (WHERE e.status = 'PENDING'), 0)
                    AND l.principal = sum(e.principal)
                    AND (SELECT balance FROM ledger_account WHERE account_code = 'LOAN_RECEIVABLES')
                        = (SELECT sum(outstanding_principal) FROM loan)
                FROM loan l JOIN loan_emi e ON e.loan_id = l.id WHERE l.id = :loan GROUP BY l.id
                """).param("loan", loan).query(Boolean.class).single()).isTrue();
    }

    private Fixture originate() throws Exception {
        return originateWithOverdueFee(0);
    }

    private Fixture originateWithOverdueFee(int fee) throws Exception {
        return originateWithTerms(fee, 0, 0);
    }

    private Fixture originateWithTerms(int fee, int annualRate, int closureRate) throws Exception {
        return originateWithTerms(fee, annualRate, closureRate, BigDecimal.ZERO);
    }

    private Fixture originateWithTerms(int fee, int annualRate, int closureRate, BigDecimal processingFeeRate) throws Exception {
        var owner = customer();
        UUID branch = lendingBranch("1200");
        UUID account = account(owner, AccountType.SAVINGS, branch);
        var terms = json.createObjectNode().put("code", "SERVICING-" + key()).put("name", "Servicing test").put("active", true)
                .put("minimumAmount", 1).put("maximumAmount", 100000).put("annualInterestRate", annualRate)
                .put("minimumTenureMonths", 1).put("maximumTenureMonths", 36).put("minimumAge", 18)
                .put("maximumAge", 100).put("minimumTrustScore", 50).put("overdueFee", fee)
                .put("earlyClosureFeeRate", closureRate).put("processingFeeRate", processingFeeRate);
        var product = json.readTree(mvc.perform(send(admin, "/api/v1/admin/loan-products", terms, key()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("productId").asString();
        var request = json.createObjectNode().put("loanProductId", product).put("branchId", branch.toString())
                .put("requestedAmount", 1200).put("requestedTenureMonths", 12).put("previewedProductVersion", 1)
                .put("disbursementAccountId", account.toString()).put("automaticEmiConsent", true);
        String key = key();
        String challenge = APPLICATIONS + "/disbursement-account-challenges";
        UUID proof = prove(owner, challenge, request, key);
        var application = json.readTree(mvc.perform(send(owner, APPLICATIONS, request.put("verificationChallengeId", proof.toString()), key))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("applicationId").asString();
        var decision = json.createObjectNode().put("decision", "APPROVE");
        var result = json.readTree(mvc.perform(send(branchManager,
                "/api/v1/manager/branches/" + branch + "/loan-applications/" + application + "/decision", decision, key()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        UUID loan = UUID.fromString(result.path("review").path("application").path("loanId").asString());
        return new Fixture(owner, branch, account, loan);
    }

    private Actor customer() {
        var owner = actor(UserRole.CUSTOMER);
        UUID id = jdbc.sql("SELECT id FROM customer WHERE user_account_id = :id").param("id", owner.userId()).query(UUID.class).single();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> scores.initialize(id));
        return owner;
    }

    private UUID lendingBranch(String funding) {
        jdbc.sql("UPDATE bank_configuration SET initial_branch_funding = :funding WHERE id = 1")
                .param("funding", new BigDecimal(funding)).update();
        try {
            return createBranchFor(branchManager);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET initial_branch_funding = 5 WHERE id = 1").update();
        }
    }

    private Instant firstDue(UUID loan) {
        return firstDueDate(loan).atTime(12, 0).atZone(Loan.BUSINESS_ZONE).toInstant();
    }

    private LocalDate firstDueDate(UUID loan) {
        return jdbc.sql("SELECT due_date FROM loan_emi WHERE loan_id = :id AND installment_number = 1")
                .param("id", loan).query(LocalDate.class).single();
    }

    private BigDecimal branchFunds(UUID branchId) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", "BRANCH_FUNDS:" + branchId).query(BigDecimal.class).single();
    }

    private String proofStatus(UUID reference) {
        return jdbc.sql("SELECT status FROM otp_challenge WHERE challenge_reference = :id").param("id", reference)
                .query(String.class).single();
    }

    private UUID proveChange(Actor owner, String path, ObjectNode body, String key) throws Exception {
        return prove(owner, path + "/challenges", body, key);
    }

    private UUID prove(Actor owner, String path, ObjectNode body, String key) throws Exception {
        var challenge = json.readTree(mvc.perform(send(owner, path, body, key)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        UUID reference = UUID.fromString(challenge.path("challengeId").asString());
        mvc.perform(send(owner, path + "/" + reference + "/verify", body.deepCopy().put("code", CODE), key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VERIFIED"));
        return reference;
    }

    private static MockHttpServletRequestBuilder change(Actor owner, String path, ObjectNode body, String key, UUID proof) {
        ObjectNode payload = body.deepCopy();
        if (proof != null) {
            payload.put("verificationChallengeId", proof.toString());
        }
        return put(path).with(as(owner)).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", key)
                .content(payload.toString());
    }

    private record CollectionWindow(Instant opens, Instant closes) {}

    private record Fixture(Actor owner, UUID branch, UUID account, UUID loan) {}
}
