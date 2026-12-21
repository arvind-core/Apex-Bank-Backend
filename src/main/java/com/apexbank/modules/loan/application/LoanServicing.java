package com.apexbank.modules.loan.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.query.AccountAccess.PaymentSource;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.LoanAction;
import com.apexbank.modules.finance.application.central.LoanRepaymentPosting;
import com.apexbank.modules.finance.application.central.LoanRepaymentPosting.Components;
import com.apexbank.modules.finance.application.central.LoanRepaymentPosting.Method;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.loan.domain.LoanClosurePricing;
import com.apexbank.modules.loan.domain.LoanEmi;
import com.apexbank.modules.loan.application.LoanPortfolio.ClosureQuote;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class LoanServicing {
    private static final Duration RETENTION = Duration.ofDays(1);
    private final ObjectProvider<CustomerAccountOtp> otpProvider;
    private final AccountAccess accounts;
    private final LoanRepaymentPosting posting;
    private final LoanDeadlines deadlines;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;
    private final EntityManager records;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public Challenge startMandate(AuthenticatedIdentity actor, UUID loan, UUID account, String key, String ip) {
        var request = mandateRequest(loan, account);
        return otp().startLoanServicing(actor, loan, LoanAction.PAYMENT_ACCOUNT, request, key, ip,
                () -> mandateTerms(actor, loan, account, request, key));
    }

    public Challenge verifyMandate(AuthenticatedIdentity actor, UUID loan, UUID account, String key, UUID proof,
                                   String code, String ip) {
        var request = mandateRequest(loan, account);
        return otp().verifyLoanServicing(actor, loan, LoanAction.PAYMENT_ACCOUNT, proof, code, ip,
                () -> mandateTerms(actor, loan, account, request, key));
    }

    public Mandate replaceMandate(AuthenticatedIdentity actor, UUID loan, UUID account, String key, UUID proof) {
        var request = mandateRequest(loan, account);
        var scope = Scope.authenticated(actor.userId(), "LOAN_PAYMENT_ACCOUNT");
        var result = new TransactionTemplate(transactions).execute(tx -> {
            UUID owner = authorize(actor, loan);
            var replay = idempotency.replaySnapshot(scope, key, request);
            if (replay.isPresent()) {
                return replay.get();
            }
            return idempotency.executeWithSnapshot(scope, key, request, RETENTION, () -> {
                var locked = lockMandate(owner, loan, account, key);
                var contract = locked.loan();
                var terms = binding(contract, request, key).build().digest();
                otp().consumeLoanServicing(actor, loan, LoanAction.PAYMENT_ACCOUNT, request, key, terms, proof);
                Instant time = now();
                UUID change = UUID.randomUUID();
                jdbc.sql("""
                        INSERT INTO loan_mandate_change (id, loan_id, customer_id, servicing_version, previous_account_id,
                            account_id, changed_at, proof_ref, submission_digest)
                        VALUES (:id, :loan, :owner, :version, :previous, :account, :time, :proof, :digest)
                        """).param("id", change).param("loan", loan).param("owner", owner)
                        .param("version", contract.getServicingVersion() + 1).param("previous", contract.getEmiPaymentAccountId())
                        .param("account", account).param("time", utc(time)).param("proof", proof)
                        .param("digest", IdempotencyService.digestKey(key)).update();
                contract.replacePaymentAccount(account, time);
                audit.recordActorEvent(actor.userId(), actor.role(), contract.getServicingBranchId(),
                        "LOAN_PAYMENT_ACCOUNT_CHANGED", "LOAN_MANDATE_CHANGE", change.toString());
                return new Snapshot(change, json.writeValueAsString(new Mandate(loan, account, contract.getServicingVersion())));
            });
        });
        return json.readValue(result.payload(), Mandate.class);
    }

    public Challenge startPayment(AuthenticatedIdentity actor, UUID loan, Payment request, String key, String ip) {
        return otp().startLoanServicing(actor, loan, LoanAction.EMI_PAYMENT, request.fingerprint(loan), key, ip,
                () -> paymentTerms(actor, loan, request, key));
    }

    public Challenge verifyPayment(AuthenticatedIdentity actor, UUID loan, Payment request, String key, UUID proof,
                                   String code, String ip) {
        return otp().verifyLoanServicing(actor, loan, LoanAction.EMI_PAYMENT, proof, code, ip,
                () -> paymentTerms(actor, loan, request, key));
    }

    public Receipt pay(AuthenticatedIdentity actor, UUID loan, Payment request, String key, UUID proof) {
        var fingerprint = request.fingerprint(loan);
        var scope = Scope.authenticated(actor.userId(), "LOAN_EMI_PAYMENT");
        var result = new TransactionTemplate(transactions).execute(tx -> {
            UUID owner = authorize(actor, loan);
            var replay = idempotency.replaySnapshot(scope, key, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
            return idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION, () -> {
                var locked = lockPayment(owner, loan, request, key);
                var assessments = deadlines.assess(locked.loan(), now());
                var plan = plan(locked.loan(), request);
                otp().consumeLoanServicing(actor, loan, LoanAction.EMI_PAYMENT, fingerprint, key,
                        paymentBinding(locked.loan(), fingerprint, key, plan), proof);
                var method = request.mode() == Mode.DUE ? Method.LOAN_EMI_DUE : Method.LOAN_EMI_ADVANCE;
                var receipt = post(locked, plan, method, actor, proof, IdempotencyService.digestKey(key), null, assessments);
                return new Snapshot(receipt.eventId(), json.writeValueAsString(receipt.response()));
            });
        });
        var receipt = json.readValue(result.payload(), Receipt.class);
        if ("FAILED".equals(receipt.status())) {
            throw conflict("INSUFFICIENT_FUNDS", "The account cannot cover the full loan payment.");
        }
        return receipt;
    }

    public Challenge startClosure(AuthenticatedIdentity actor, UUID loan, Closure request, String key, String ip) {
        return otp().startLoanServicing(actor, loan, LoanAction.EARLY_CLOSURE, request.fingerprint(loan), key, ip,
                () -> closureTerms(actor, loan, request, key));
    }

    public Challenge verifyClosure(AuthenticatedIdentity actor, UUID loan, Closure request, String key, UUID proof,
                                   String code, String ip) {
        return otp().verifyLoanServicing(actor, loan, LoanAction.EARLY_CLOSURE, proof, code, ip,
                () -> closureTerms(actor, loan, request, key));
    }

    public ClosureReceipt close(AuthenticatedIdentity actor, UUID loanId, Closure request, String key, UUID proof) {
        var fingerprint = request.fingerprint(loanId);
        var scope = Scope.authenticated(actor.userId(), "LOAN_EARLY_CLOSURE");
        var result = new TransactionTemplate(transactions).execute(tx -> {
            UUID owner = authorize(actor, loanId);
            var replay = idempotency.replaySnapshot(scope, key, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
            return idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION, () -> {
                var locked = lockClosure(owner, loanId, request.sourceAccountId(), key);
                var assessments = deadlines.assess(locked.loan(), now());
                var settlement = closurePlan(locked.loan(), request);
                otp().consumeLoanServicing(actor, loanId, LoanAction.EARLY_CLOSURE, fingerprint, key,
                        paymentBinding(locked.loan(), fingerprint, key, settlement.plan()), proof);
                var posted = post(locked, settlement.plan(), Method.LOAN_EARLY_CLOSURE, actor, proof,
                        IdempotencyService.digestKey(key), null, assessments);
                var receipt = new ClosureReceipt(posted.response().paymentReference(), loanId, posted.response().status(),
                        posted.response().totalPaid(), locked.loan().getClosedAt(), settlement.quote());
                return new Snapshot(posted.eventId(), json.writeValueAsString(receipt));
            });
        });
        var receipt = json.readValue(result.payload(), ClosureReceipt.class);
        if ("FAILED".equals(receipt.status())) {
            throw conflict("INSUFFICIENT_FUNDS", "The account cannot cover the full loan closure.");
        }
        return receipt;
    }

    private String closureTerms(AuthenticatedIdentity actor, UUID id, Closure request, String key) {
        var locked = lockClosure(authorize(actor, id), id, request.sourceAccountId(), key);
        return paymentBinding(locked.loan(), request.fingerprint(id), key, closurePlan(locked.loan(), request).plan());
    }

    private Settlement closurePlan(Loan loan, Closure request) {
        var asOf = LocalDate.ofInstant(now(), Loan.BUSINESS_ZONE);
        if (!asOf.equals(request.asOf()) || loan.getServicingVersion() != request.servicingVersion()) {
            throw conflict("STALE_LOAN_QUOTE", "The loan or business date changed. Obtain a fresh closure quote.");
        }
        var schedule = records.createQuery("""
                from LoanEmi e where e.loanId = :loan order by e.installmentNumber
                """, LoanEmi.class).setParameter("loan", loan.getId()).setMaxResults(360).getResultList();
        var installments = schedule.stream().map(emi -> new LoanClosurePricing.Installment(emi.getId(), emi.getDueDate(),
                emi.getInterest(), allocation(loan, emi, asOf).charges(), emi.getPaidAt() == null)).toList();
        var price = LoanClosurePricing.calculate(loan.getOriginationDate(), asOf, loan.getOutstandingPrincipal(),
                loan.getEarlyClosureFeeRate(), installments);
        var pending = schedule.stream().filter(emi -> emi.getPaidAt() == null).toList();
        var items = new ArrayList<Allocation>(pending.size());
        for (int index = 0; index < pending.size(); index++) {
            var part = price.portions().get(index);
            items.add(new Allocation(pending.get(index), part.interest(), part.charges(), part.future()));
        }
        return new Settlement(Plan.of(asOf, items, price.fee()), ClosureQuote.from(loan.getId(), asOf, loan.getServicingVersion(), price));
    }

    private Posted post(Locked locked, Plan plan, Method method, AuthenticatedIdentity actor, UUID proof, String digest,
                        Slot slot, List<LoanDeadlines.Decision> assessments) {
        var loan = locked.loan();
        var account = locked.source();
        var source = new LoanRepaymentPosting.Source(account.id(), account.branchId(), account.number(), account.balance());
        var event = posting.post(loan.getId(), loan.getServicingBranchId(), source, method, plan.amounts(), result -> {
            if (!plan.date().equals(LocalDate.ofInstant(result.time(), Loan.BUSINESS_ZONE))) {
                throw conflict("CONCURRENT_LOAN_OPERATION", "The business date changed during payment.");
            }
            if (slot != null && !slot.openAt(result.time())) {
                throw conflict("CONCURRENT_LOAN_OPERATION", "The collection window elapsed during payment.");
            }
            recordPayment(loan, account, plan, result.id(), proof, digest);
            deadlines.score(loan, assessments);
            if (slot != null) {
                finishSlot(slot, result.success() ? "PAID" : "INSUFFICIENT_FUNDS", result.time(), result.id());
            }
            if (result.success()) {
                for (var item : plan.items()) {
                    recordAllocation(loan.getId(), result.id(), item);
                    if (method == Method.LOAN_EARLY_CLOSURE) {
                        item.installment().closeEarly(item.future(), result.time());
                    } else {
                        item.installment().pay(result.time());
                    }
                    if (method != Method.LOAN_EARLY_CLOSURE || !item.future()) {
                        deadlines.timely(loan, item.installment(), result.time());
                    }
                }
                accounts.debitLoanPayment(account, plan.amounts().total(), result.time());
                loan.repay(plan.amounts().principal().value(), result.time());
                records.flush();
                retireSlots(plan.items(), result.time());
                if (!loan.active()) {
                    deadlines.payoff(loan, result.time());
                }
            } else if (slot != null) {
                audit.recordSystemOutcome("LOAN_EMI_COLLECTION_FAILURE_NOTIFICATION_REQUIRED", "LOAN_EMI", slot.emi().toString(),
                        AuditCommunication.customer(NotificationType.LOAN_COLLECTION_FAILED, loan.getCustomerId(), slot.emi()));
            }
            String action = result.success() ? "LOAN_PAYMENT_POSTED" : "LOAN_PAYMENT_DECLINED";
            if (actor == null) {
                audit.recordSystemEvent(action, "FINANCIAL_TRANSACTION", result.id().toString());
            } else if (result.success()) {
                audit.recordActorEvent(actor.userId(), actor.role(), loan.getServicingBranchId(),
                        action, "FINANCIAL_TRANSACTION", result.id().toString());
            } else {
                audit.recordActorOutcome(actor.userId(), actor.role(), loan.getServicingBranchId(),
                        action, "FINANCIAL_TRANSACTION", result.id().toString(),
                        AuditCommunication.user(NotificationType.LOAN_PAYMENT_FAILED, actor.userId(), result.id()));
            }
        });
        var receipt = new Receipt(event.reference(), loan.getId(),
                event.success() ? plan.items().stream().map(item -> item.installment().getId()).toList() : List.of(),
                event.success() ? plan.amounts().total().value() : Money.ZERO.value(), loan.getOutstandingPrincipal(),
                event.success() ? "SUCCESS" : "FAILED");
        return new Posted(event.id(), receipt);
    }

    private void recordPayment(Loan loan, PaymentSource source, Plan plan, UUID event, UUID proof, String digest) {
        var amounts = plan.amounts();
        jdbc.sql("""
                INSERT INTO loan_payment (financial_transaction_id, loan_id, customer_id, source_account_id,
                    source_branch_id, servicing_branch_id, principal, interest, charges, closure_fee, proof_ref, submission_digest)
                VALUES (:event, :loan, :owner, :account, :sourceBranch, :branch, :principal, :interest, :charges, :fee, :proof, :digest)
                """).param("event", event).param("loan", loan.getId()).param("owner", loan.getCustomerId())
                .param("account", source.id()).param("sourceBranch", source.branchId()).param("branch", loan.getServicingBranchId())
                .param("principal", amounts.principal().value()).param("interest", amounts.interest().value())
                .param("charges", amounts.charges().value()).param("fee", plan.closureFee()).param("proof", proof, java.sql.Types.OTHER)
                .param("digest", digest, java.sql.Types.VARCHAR).update();
    }

    private void recordAllocation(UUID loan, UUID event, Allocation item) {
        jdbc.sql("""
                INSERT INTO loan_payment_allocation (financial_transaction_id, loan_id, installment_id, principal, interest, charges)
                VALUES (:event, :loan, :emi, :principal, :interest, :charges)
                """).param("event", event).param("loan", loan).param("emi", item.installment().getId())
                .param("principal", item.installment().getPrincipal()).param("interest", item.interest())
                .param("charges", item.charges()).update();
    }

    private String mandateTerms(AuthenticatedIdentity actor, UUID loan, UUID account, RequestFingerprint request, String key) {
        var locked = lockMandate(authorize(actor, loan), loan, account, key);
        return binding(locked.loan(), request, key).build().digest();
    }

    private String paymentTerms(AuthenticatedIdentity actor, UUID loan, Payment request, String key) {
        var locked = lockPayment(authorize(actor, loan), loan, request, key);
        return paymentBinding(locked.loan(), request.fingerprint(loan), key, plan(locked.loan(), request));
    }

    private UUID authorize(AuthenticatedIdentity actor, UUID loan) {
        UUID owner = accounts.lockCustomer(actor);
        if (!jdbc.sql("SELECT EXISTS (SELECT FROM loan WHERE id = :loan AND customer_id = :owner)")
                .param("loan", loan).param("owner", owner).query(Boolean.class).single()) {
            throw new ApexBankException("LOAN_NOT_FOUND", HttpStatus.NOT_FOUND, "The loan was not found.");
        }
        return owner;
    }

    private Locked lockMandate(UUID owner, UUID loan, UUID account, String key) {
        requireUnused(owner, key, LoanAction.PAYMENT_ACCOUNT);
        var locked = lock(owner, loan, account);
        if (!accounts.canReplaceLoanMandate(locked.source(), now())) {
            throw conflict("INVALID_PAYMENT_ACCOUNT", "The selected account is unavailable for automatic payment.");
        }
        if (account.equals(locked.loan().getEmiPaymentAccountId())) {
            throw conflict("CONCURRENT_LOAN_OPERATION", "The account is already the automatic payment account.");
        }
        return locked;
    }

    private Locked lockPayment(UUID owner, UUID loan, Payment request, String key) {
        requireUnused(owner, key, LoanAction.EMI_PAYMENT);
        return lock(owner, loan, request.sourceAccountId());
    }

    private Locked lockClosure(UUID owner, UUID loan, UUID account, String key) {
        requireUnused(owner, key, LoanAction.EARLY_CLOSURE);
        return lock(owner, loan, account, "LOAN_ALREADY_CLOSED");
    }

    private Locked lock(UUID owner, UUID id, UUID account) {
        return lock(owner, id, account, "LOAN_NOT_PAYABLE");
    }

    private Locked lock(UUID owner, UUID id, UUID account, String closedCode) {
        var source = accounts.lockLoanPaymentSource(owner, account);
        var loan = records.find(Loan.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (!loan.active()) {
            throw conflict(closedCode, "The loan is closed.");
        }
        if (!source.active()) {
            throw conflict("ACCOUNT_NOT_ACTIVE", "The source account is unavailable for loan payment.");
        }
        return new Locked(loan, source);
    }

    private void requireUnused(UUID owner, String key, LoanAction action) {
        String table = action == LoanAction.PAYMENT_ACCOUNT ? "loan_mandate_change" : "loan_payment";
        if (jdbc.sql("SELECT EXISTS (SELECT FROM " + table + " WHERE customer_id = :owner AND submission_digest = :digest)")
                .param("owner", owner).param("digest", IdempotencyService.digestKey(key)).query(Boolean.class).single()) {
            throw conflict("IDEMPOTENCY_CONFLICT", "This key already identifies a finalized loan operation.");
        }
    }

    private Plan plan(Loan loan, Payment request) {
        var today = LocalDate.ofInstant(now(), Loan.BUSINESS_ZONE);
        var pending = unpaid(loan, request.count());
        if (request.mode() == Mode.DUE) {
            if (pending.isEmpty() || pending.getFirst().getDueDate().isAfter(today)) {
                throw conflict("LOAN_NOT_PAYABLE", "There is no currently due installment.");
            }
        } else if (pending.size() != request.count() || !pending.getFirst().getDueDate().isAfter(today)
                || pending.getLast().getInstallmentNumber() - pending.getFirst().getInstallmentNumber() + 1 != pending.size()) {
            throw conflict("INVALID_ADVANCE_PAYMENT", "Advance payment requires consecutive future installments and no arrears.");
        }
        return Plan.of(today, pending.stream().map(emi -> allocation(loan, emi, today)).toList());
    }

    private List<LoanEmi> unpaid(Loan loan, int count) {
        return records.createQuery("""
                from LoanEmi e where e.loanId = :loan and e.status in ('PENDING', 'OVERDUE') order by e.installmentNumber
                """, LoanEmi.class).setParameter("loan", loan.getId()).setMaxResults(count).getResultList();
    }

    private static Allocation allocation(Loan loan, LoanEmi emi, LocalDate today) {
        var fee = today.isBefore(emi.getDueDate().plusDays(loan.getLateChargeDays())) ? Money.ZERO.value() : loan.getOverdueFee();
        return new Allocation(emi, emi.getInterest(), fee, emi.getDueDate().isAfter(today));
    }

    void assess(UUID loanId) {
        var loan = records.find(Loan.class, loanId, LockModeType.PESSIMISTIC_WRITE);
        if (loan != null && loan.active()) {
            deadlines.score(loan, deadlines.assess(loan, now()));
        }
    }

    void collect(UUID loanId, UUID emi, int ordinal) {
        var observed = pendingSlot(emi, ordinal);
        if (observed == null) {
            return;
        }
        var source = observed.openAt(now()) ? accounts.lockLoanPaymentSource(observed.owner(), observed.account()) : null;
        var loan = records.find(Loan.class, loanId, LockModeType.PESSIMISTIC_WRITE);
        var slot = pendingSlot(emi, ordinal);
        if (slot == null || loan == null || !slot.loan().equals(loanId)) {
            return;
        }
        var time = now();
        if (!time.isBefore(slot.closes())) {
            finishSlot(slot, "MISSED_WINDOW", time, null);
            return;
        }
        if (!slot.openAt(time) || source == null || !slot.account().equals(source.id())) {
            return;
        }
        var installment = records.find(LoanEmi.class, emi);
        if (!loan.active() || installment.getPaidAt() != null) {
            finishSlot(slot, "SATISFIED", time, null);
            return;
        }
        var assessments = deadlines.assess(loan, time);
        var first = unpaid(loan, 1).getFirst();
        if (!first.getId().equals(emi)) {
            finishSlot(slot, "BLOCKED_BY_ARREARS", time, null);
            deadlines.score(loan, assessments);
        } else if (!source.active()) {
            finishSlot(slot, "SOURCE_UNAVAILABLE", time, null);
            deadlines.score(loan, assessments);
            audit.recordSystemOutcome("LOAN_EMI_COLLECTION_FAILURE_NOTIFICATION_REQUIRED", "LOAN_EMI", emi.toString(),
                    AuditCommunication.customer(NotificationType.LOAN_COLLECTION_FAILED, loan.getCustomerId(), emi));
        } else {
            LocalDate date = LocalDate.ofInstant(time, Loan.BUSINESS_ZONE);
            var plan = Plan.of(date, List.of(allocation(loan, installment, date)));
            post(new Locked(loan, source), plan, Method.LOAN_EMI_AUTOMATIC, null, null, null, slot, assessments);
        }
    }

    private Slot pendingSlot(UUID emi, int ordinal) {
        return jdbc.sql("""
                SELECT s.loan_id, l.customer_id, l.emi_payment_account_id, s.opens_at, s.closes_at
                FROM loan_collection_slot s JOIN loan l ON l.id = s.loan_id
                WHERE s.installment_id = :emi AND s.slot = :slot AND s.outcome IS NULL
                """).param("emi", emi).param("slot", ordinal).query((row, index) -> new Slot(emi, ordinal,
                        row.getObject("loan_id", UUID.class), row.getObject("customer_id", UUID.class),
                        row.getObject("emi_payment_account_id", UUID.class), row.getObject("opens_at", OffsetDateTime.class).toInstant(),
                        row.getObject("closes_at", OffsetDateTime.class).toInstant())).optional().orElse(null);
    }

    private void finishSlot(Slot slot, String outcome, Instant time, UUID event) {
        jdbc.sql("""
                UPDATE loan_collection_slot SET outcome = :outcome, finished_at = :time, financial_transaction_id = :event
                WHERE installment_id = :emi AND slot = :slot AND outcome IS NULL
                """).param("outcome", outcome).param("time", utc(time)).param("event", event, java.sql.Types.OTHER)
                .param("emi", slot.emi()).param("slot", slot.ordinal()).update();
    }

    private void retireSlots(List<Allocation> items, Instant time) {
        jdbc.sql("""
                UPDATE loan_collection_slot SET outcome = CASE WHEN closes_at <= :time THEN 'MISSED_WINDOW' ELSE 'SATISFIED' END,
                    finished_at = :time WHERE installment_id IN (:emis) AND outcome IS NULL
                """).param("time", utc(time)).param("emis", items.stream().map(item -> item.installment().getId()).toList()).update();
    }

    private static RequestFingerprint mandateRequest(UUID loan, UUID account) {
        return RequestFingerprint.builder("LoanPaymentAccount").uuid("loan", loan).uuid("source", account).build();
    }

    private static RequestFingerprint.Builder binding(Loan loan, RequestFingerprint request, String key) {
        return RequestFingerprint.builder("LoanServicingAuthorization").uuid("owner", loan.getCustomerId())
                .longValue("version", loan.getServicingVersion()).text("request", request.digest())
                .text("key", IdempotencyService.digestKey(key));
    }

    private static String paymentBinding(Loan loan, RequestFingerprint request, String key, Plan plan) {
        var binding = binding(loan, request, key).text("businessDate", plan.date().toString());
        if (plan.earlyClosure()) {
            binding.decimal("closureFee", plan.closureFee());
        }
        for (var item : plan.items()) {
            var emi = item.installment();
            String prefix = "emi." + emi.getInstallmentNumber();
            binding.uuid(prefix + ".id", emi.getId()).decimal(prefix + ".principal", emi.getPrincipal())
                    .decimal(prefix + ".interest", item.interest()).decimal(prefix + ".charges", item.charges());
        }
        return binding.build().digest();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private CustomerAccountOtp otp() {
        var otp = otpProvider.getIfAvailable();
        if (otp == null) {
            throw new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Loan servicing verification is temporarily unavailable.");
        }
        return otp;
    }

    private static OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public enum Mode { DUE, ADVANCE }

    public record Payment(UUID sourceAccountId, Mode mode, Integer numberOfEmis) {
        public Payment {
            if (mode == null || mode == Mode.DUE && numberOfEmis != null
                    || mode == Mode.ADVANCE && (numberOfEmis == null || numberOfEmis < 1 || numberOfEmis > 360)) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid EMI payment mode or count.");
            }
        }

        int count() {
            return mode == Mode.DUE ? 1 : numberOfEmis;
        }

        RequestFingerprint fingerprint(UUID loan) {
            return RequestFingerprint.builder("LoanEmiPayment").uuid("loan", loan).uuid("source", sourceAccountId)
                    .text("mode", mode.name()).longValue("count", count()).build();
        }
    }

    public record Mandate(UUID loanId, UUID accountId, long servicingVersion) {}

    public record Receipt(String paymentReference, UUID loanId, List<UUID> paidEmis, BigDecimal totalPaid,
                          BigDecimal loanOutstandingPrincipal, String status) {}

    public record Closure(UUID sourceAccountId, LocalDate asOf, long servicingVersion) {
        RequestFingerprint fingerprint(UUID loan) {
            return RequestFingerprint.builder("LoanEarlyClosure").uuid("loan", loan).uuid("source", sourceAccountId)
                    .text("asOf", asOf.toString()).longValue("version", servicingVersion).build();
        }
    }

    public record ClosureReceipt(String paymentReference, UUID loanId, String status, BigDecimal totalPaid,
                                 Instant closedAt, ClosureQuote settlement) {}

    private record Locked(Loan loan, PaymentSource source) {}
    private record Posted(UUID eventId, Receipt response) {}
    private record Allocation(LoanEmi installment, BigDecimal interest, BigDecimal charges, boolean future) {}
    private record Settlement(Plan plan, ClosureQuote quote) {}

    private record Slot(UUID emi, int ordinal, UUID loan, UUID owner, UUID account, Instant opens, Instant closes) {
        boolean openAt(Instant time) {
            return !time.isBefore(opens) && time.isBefore(closes);
        }
    }

    private record Plan(LocalDate date, List<Allocation> items, Components amounts, BigDecimal closureFee, boolean earlyClosure) {
        static Plan of(LocalDate date, List<Allocation> items) {
            return of(date, items, null);
        }

        static Plan of(LocalDate date, List<Allocation> items, BigDecimal closureFee) {
            BigDecimal principal = BigDecimal.ZERO;
            BigDecimal interest = BigDecimal.ZERO;
            BigDecimal fee = closureFee == null ? Money.ZERO.value() : closureFee;
            BigDecimal charges = fee;
            for (var item : items) {
                principal = principal.add(item.installment().getPrincipal());
                interest = interest.add(item.interest());
                charges = charges.add(item.charges());
            }
            return new Plan(date, items, new Components(Money.positive(principal), Money.nonnegative(interest),
                    Money.nonnegative(charges)), fee, closureFee != null);
        }
    }
}
