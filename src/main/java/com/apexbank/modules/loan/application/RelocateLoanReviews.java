package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.branchtransfer.AccountBranchRelocated;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.organization.application.decommission.BranchServicingRelocated;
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
                UPDATE loan_application SET review_branch_id = :destination, review_relocation_id = :relocation,
                    review_decommission_id = NULL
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

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void consolidate(BranchServicingRelocated move) {
        if (!move.loanReviews().isEmpty()) {
            jdbc.sql("""
                    UPDATE loan_application SET review_branch_id = :destination, review_relocation_id = NULL,
                        review_decommission_id = :operation
                    WHERE id IN (:reviews) AND coalesce(review_branch_id, branch_id) = :source
                    RETURNING id
                    """).param("destination", move.destinationBranchId()).param("operation", move.operationId())
                    .param("reviews", move.loanReviews()).param("source", move.sourceBranchId())
                    .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                            "LOAN_REVIEW_BRANCH_RELOCATED", "LOAN_APPLICATION", id.toString()));
        }
        if (!move.loans().isEmpty()) {
            jdbc.sql("""
                    UPDATE loan SET servicing_branch_id = :destination, servicing_version = servicing_version + 1,
                        servicing_decommission_id = :operation
                    WHERE id IN (:loans) AND servicing_branch_id = :source AND status = 'ACTIVE'
                    RETURNING id
                    """).param("destination", move.destinationBranchId()).param("operation", move.operationId())
                    .param("loans", move.loans()).param("source", move.sourceBranchId())
                    .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                            "LOAN_SERVICING_BRANCH_RELOCATED", "LOAN", id.toString()));
        }
    }
}
