package com.apexbank.modules.loan.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.Getter;

@Entity
@Getter
public class LoanEmi {
    @Id private UUID id;
    private UUID loanId;
    private int installmentNumber;
    private LocalDate dueDate;
    private BigDecimal amount;
    private BigDecimal principal;
    private BigDecimal interest;
    private BigDecimal remainingPrincipal;
    private String status;
    private Instant paidAt;

    protected LoanEmi() {}

    public LoanEmi(UUID loanId, LoanRepaymentSchedule.Installment entry) {
        this.id = UUID.randomUUID();
        this.loanId = loanId;
        installmentNumber = entry.number();
        dueDate = entry.dueDate();
        amount = entry.amount();
        principal = entry.principal();
        interest = entry.interest();
        remainingPrincipal = entry.remainingPrincipal();
        status = "PENDING";
    }

    public void pay(Instant time) {
        settle("PAID", time);
    }

    public void closeEarly(boolean future, Instant time) {
        settle(future ? "WAIVED" : "EARLY_SETTLED", time);
    }

    private void settle(String terminalStatus, Instant time) {
        if (!"PENDING".equals(status) && !"OVERDUE".equals(status)) {
            throw new IllegalStateException("The installment is already satisfied");
        }
        status = terminalStatus;
        paidAt = time;
    }

    public void assessOverdue() {
        if (!"PENDING".equals(status)) {
            throw new IllegalStateException("The installment cannot be assessed again");
        }
        status = "OVERDUE";
    }

    public Instant deadline() {
        return dueDate.plusDays(1).atStartOfDay(Loan.BUSINESS_ZONE).toInstant();
    }
}
