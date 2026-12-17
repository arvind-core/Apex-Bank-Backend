package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.lifecycle.AccountPaymentSourceCheck;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.loan.domain.LoanApplication;
import com.apexbank.modules.loan.domain.LoanEmi;
import com.apexbank.modules.loan.domain.LoanTerms;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class LoanContracts {
    private final LoanDisbursementPosting posting;
    private final AccountAccess accounts;
    private final ManagerBranchAccess branches;
    private final EntityManager records;
    private final AuditRecorder audit;

    boolean affordable(LoanApplication application, BigDecimal amount) {
        return posting.canFund(application.getBranchId(), Money.positive(amount));
    }

    LoanDisbursementPosting.Outcome originate(LoanApplication application, LoanTerms terms, BigDecimal principal,
                                                UUID manager, String reason, AuthenticatedIdentity actor, Instant now) {
        var owner = application.getCustomerId();
        var account = accounts.lockLoanPaymentSource(owner, application.getDisbursementAccountId());
        var destination = new LoanDisbursementPosting.Destination(account.id(), account.number(), account.balance());
        var branch = application.getBranchId();
        var schedule = LoanProducts.quote(terms, principal, application.getRequestedTenureMonths(),
                LocalDate.ofInstant(now, Loan.BUSINESS_ZONE));
        var instruction = new LoanDisbursementPosting.Instruction(application.getId(), UUID.randomUUID(), owner,
                branch, branches.reviewBranchName(branch), destination, Money.positive(schedule.grossAmount()),
                Money.nonnegative(schedule.processingFee()), now);
        return posting.post(instruction, funded -> {
            if (!funded.time().isBefore(application.getValidTill())) {
                throw new ApexBankException("LOAN_APPLICATION_ALREADY_RESOLVED", HttpStatus.CONFLICT,
                        "The deadline passed before the loan could be posted.");
            }
            application.disburse(instruction.loanId(), manager, reason, funded.time());
            accounts.creditLoanProceeds(owner, destination.accountId(), funded.net(), funded.time());
            issue(application, terms, principal, funded);
            if (actor == null) {
                audit.recordSystemEvent("LOAN_DISBURSED", "LOAN", instruction.loanId().toString());
            } else {
                audit.recordActorEvent(actor.userId(), actor.role(), branch, "LOAN_DISBURSED",
                        "LOAN", instruction.loanId().toString(), null, AuditState.status("ACTIVE"), null);
            }
        });
    }

    public void issue(LoanApplication application, LoanTerms terms, BigDecimal principal, LoanDisbursementPosting.Funded funded) {
        var repayment = LoanProducts.quote(terms, principal, application.getRequestedTenureMonths(),
                LocalDate.ofInstant(funded.time(), Loan.BUSINESS_ZONE));
        var loan = Loan.open(application, funded.eventId(), funded.time(), terms, repayment);
        records.persist(loan);
        for (var entry : repayment.installments()) {
            records.persist(new LoanEmi(loan.getId(), entry));
        }
    }

    @EventListener
    public void requireCompatibleAccountOperation(AccountPaymentSourceCheck check) {
        var active = records.createQuery("""
                select l.id from Loan l where l.emiPaymentAccountId = :account and l.status = 'ACTIVE'
                """, UUID.class).setParameter("account", check.accountId()).setMaxResults(1).getResultList();
        if (!active.isEmpty()) {
            String code = check.operation() == AccountPaymentSourceCheck.Operation.CLOSURE
                    ? "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE" : "ACCOUNT_SUSPENSION_NOT_ALLOWED";
            throw new ApexBankException(code, HttpStatus.CONFLICT,
                    "This account is the automatic EMI payment account for an active loan.");
        }
    }
}
