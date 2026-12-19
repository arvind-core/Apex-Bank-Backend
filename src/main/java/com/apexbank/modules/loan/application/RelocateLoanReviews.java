package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.branchtransfer.AccountBranchRelocated;
import com.apexbank.modules.audit.application.AuditRecorder;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class RelocateLoanReviews {
    private final JdbcClient jdbc;
    private final AuditRecorder audit;

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void relocate(AccountBranchRelocated move) {
        jdbc.sql("""
                UPDATE loan_application SET review_branch_id = :destination, review_relocation_id = :relocation
                WHERE customer_id = :owner AND coalesce(review_branch_id, branch_id) = :source
                    AND status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
                    AND coalesce(offer_valid_till, valid_till) > :now
                    AND (disbursement_account_id = :account OR :lastAccount
                        AND (disbursement_account_id IS NULL OR replacement_required))
                RETURNING id
                """).param("relocation", move.relocationId()).param("destination", move.destinationBranchId())
                .param("owner", move.customerId()).param("source", move.sourceBranchId()).param("account", move.accountId())
                .param("lastAccount", move.lastEligibleSourceAccount()).param("now", move.at().atOffset(ZoneOffset.UTC))
                .query(UUID.class).list().forEach(application -> audit.recordSystemEvent(
                        "LOAN_REVIEW_BRANCH_RELOCATED", "LOAN_APPLICATION", application.toString()));
    }
}
