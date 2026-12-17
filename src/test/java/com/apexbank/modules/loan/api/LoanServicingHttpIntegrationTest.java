package com.apexbank.modules.loan.api;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.application.scheduled.LoanCollectionRequested;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.LoanTestConfiguration;
import com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.TestClock;
import com.apexbank.modules.loan.application.LoanServicing;
import com.apexbank.modules.loan.application.LoanCollection;
import com.apexbank.modules.loan.application.LoanServicing.Mode;
import com.apexbank.modules.loan.application.LoanServicing.Payment;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.shared.exception.ApexBankException;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.as;
import static com.apexbank.modules.loan.api.LoanApplicationHttpIntegrationTest.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.anyString;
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

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private TestClock clock;
    @Autowired private LoanServicing servicing;
    @Autowired private LoanCollection collection;
    @Autowired private InjectCentralFunds centralFunds;
    @Autowired private TrustScoreInitializationService scores;
    @MockitoSpyBean private SecureRandomOtpGenerator generator;
    @MockitoSpyBean private AuditRecorder audit;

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
        assertThat(accountBalance(ownedShortSource)).isEqualByComparingTo("99.99");
        assertThat(jdbc.sql("""
                SELECT f.status = 'FAILED' AND NOT EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = f.id)
                FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id WHERE p.loan_id = :loan
                """).param("loan", shortLoan).query(Boolean.class).single()).isTrue();

        var request = new Payment(source, Mode.DUE, null);
        String key = key();
        UUID proof = provePayment(owner, loan, request, key);
        var result = servicing.pay(owner, loan, request, key, proof);
        assertThat(result.totalPaid()).isEqualByComparingTo("100.00");
        assertThat(result.loanOutstandingPrincipal()).isEqualByComparingTo("1100.00");
        assertThat(result.paidEmis()).hasSize(1);
        assertThat(accountBalance(source)).isEqualByComparingTo("0.00");
        assertThat(branchFunds(fixture.branch())).isEqualByComparingTo("100.00");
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
        assertThat(score(fixture.owner())).isEqualTo(51);
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1120");
        assertLoanBalances(fixture.loan());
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
        runCollection();
        runCollection();
        assertThat(slotOutcomes(fixture.loan())).containsExactly("INSUFFICIENT_FUNDS", "INSUFFICIENT_FUNDS", "INSUFFICIENT_FUNDS");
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
        assertThat(slotOutcomes(fixture.loan())).containsExactly("MISSED_WINDOW", "MISSED_WINDOW", "MISSED_WINDOW");
        assertThat(jdbc.sql("""
                SELECT s.outcome FROM loan_collection_slot s JOIN loan_emi e ON e.id = s.installment_id
                WHERE s.loan_id = :loan AND e.installment_number = 2 AND s.slot = 0
                """).param("loan", fixture.loan()).query(String.class).single()).isEqualTo("BLOCKED_BY_ARREARS");
        assertThat(accountBalance(fixture.account())).isEqualByComparingTo("1220");
        assertThat(score(fixture.owner())).isEqualTo(45);
        assertThat(jdbc.sql("""
                SELECT effective_at FROM loan_emi_outcome WHERE loan_id = :loan
                """).param("loan", fixture.loan()).query(OffsetDateTime.class).single().toInstant())
                .isEqualTo(due.plusDays(1).atStartOfDay(Loan.BUSINESS_ZONE).toInstant());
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
        var owner = customer();
        UUID branch = lendingBranch("1200");
        UUID account = account(owner, AccountType.SAVINGS, branch);
        var terms = json.createObjectNode().put("code", "SERVICING-" + key()).put("name", "Servicing test").put("active", true)
                .put("minimumAmount", 1).put("maximumAmount", 100000).put("annualInterestRate", 0)
                .put("minimumTenureMonths", 1).put("maximumTenureMonths", 36).put("minimumAge", 18)
                .put("maximumAge", 100).put("minimumTrustScore", 50).put("overdueFee", fee);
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

    private record Fixture(Actor owner, UUID branch, UUID account, UUID loan) {}
}
