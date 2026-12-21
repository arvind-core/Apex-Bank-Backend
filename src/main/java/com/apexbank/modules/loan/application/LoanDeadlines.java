package com.apexbank.modules.loan.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.loan.domain.LoanEmi;
import com.apexbank.modules.trustscore.application.scoring.RecordStatementTrustScore;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory.LoanOutcome;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
class LoanDeadlines {
    private final JdbcClient jdbc;
    private final EntityManager records;
    private final AuditRecorder audit;
    private final RecordStatementTrustScore scoring;

    /** The caller holds the loan lock. Score writes are deferred until finance has acquired its locks. */
    List<Decision> assess(Loan loan, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, Loan.BUSINESS_ZONE);
        var missed = records.createQuery("""
                from LoanEmi e where e.loanId = :loan and e.status = 'PENDING' and e.dueDate < :today
                order by e.installmentNumber
                """, LoanEmi.class).setParameter("loan", loan.getId()).setParameter("today", today)
                .setMaxResults(360).getResultList();
        var outcomes = new ArrayList<Decision>(missed.size());
        for (var emi : missed) {
            var decision = new Decision(emi.getId(), LoanOutcome.INSTALLMENT_MISSED, emi.deadline());
            record(loan, decision, now, loan.getOverdueFee());
            emi.assessOverdue();
            audit.recordSystemEvent("LOAN_EMI_MISSED_DEADLINE", "LOAN_EMI", emi.getId().toString());
            audit.recordSystemOutcome("LOAN_EMI_OVERDUE_NOTIFICATION_REQUIRED", "LOAN_EMI", emi.getId().toString(),
                    AuditCommunication.customer(NotificationType.LOAN_PAYMENT_OVERDUE, loan.getCustomerId(), emi.getId()));
            outcomes.add(decision);
        }
        return outcomes;
    }

    void timely(Loan loan, LoanEmi emi, Instant paidAt) {
        if (paidAt.isBefore(emi.deadline())) {
            var decision = new Decision(emi.getId(), LoanOutcome.INSTALLMENT_PAID_ON_TIME, paidAt);
            record(loan, decision, paidAt, Money.ZERO.value());
            score(loan, List.of(decision));
        }
    }

    void score(Loan loan, List<Decision> outcomes) {
        for (var decision : outcomes) {
            scoring.recordLoan(loan.getCustomerId(), decision.source(), decision.outcome(), decision.effectiveAt());
        }
    }

    void payoff(Loan loan, Instant paidAt) {
        audit.recordSystemEvent("LOAN_PAID_OFF", "LOAN", loan.getId().toString());
        if (!jdbc.sql("SELECT EXISTS (SELECT FROM loan_emi_outcome WHERE loan_id = :loan AND reason = 'INSTALLMENT_MISSED')")
                .param("loan", loan.getId()).query(Boolean.class).single()) {
            scoring.recordLoan(loan.getCustomerId(), loan.getId(), LoanOutcome.LOAN_PAID_OFF_CLEANLY, paidAt);
        }
    }

    private void record(Loan loan, Decision decision, Instant observed, BigDecimal fee) {
        jdbc.sql("""
                INSERT INTO loan_emi_outcome (installment_id, loan_id, reason, effective_at, observed_at, assessed_charge)
                VALUES (:emi, :loan, :reason, :effective, :observed, :fee)
                """).param("emi", decision.source()).param("loan", loan.getId()).param("reason", decision.outcome().name())
                .param("effective", decision.effectiveAt().atOffset(ZoneOffset.UTC))
                .param("observed", observed.atOffset(ZoneOffset.UTC)).param("fee", fee).update();
    }

    record Decision(UUID source, LoanOutcome outcome, Instant effectiveAt) {}
}
