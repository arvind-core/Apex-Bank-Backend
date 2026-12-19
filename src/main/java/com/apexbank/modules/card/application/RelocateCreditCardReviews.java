package com.apexbank.modules.card.application;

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
class RelocateCreditCardReviews {
    private final JdbcClient jdbc;
    private final AuditRecorder audit;

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void relocate(AccountBranchRelocated move) {
        if (!move.lastEligibleSourceAccount()) {
            return;
        }
        var now = move.at().atOffset(ZoneOffset.UTC);
        jdbc.sql("""
                UPDATE credit_card_application SET branch_id = :destination, review_relocation_id = :relocation,
                    submitted_branch_snapshot = coalesce(submitted_branch_snapshot, branch_id), review_decommission_id = NULL
                WHERE customer_id = :owner AND branch_id = :source AND status = 'APPLICATION' AND valid_till > :now
                RETURNING id
                """).param("destination", move.destinationBranchId()).param("relocation", move.relocationId())
                .param("owner", move.customerId()).param("source", move.sourceBranchId()).param("now", now)
                .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                        "CREDIT_CARD_APPLICATION_BRANCH_RELOCATED", "CREDIT_CARD_APPLICATION", id.toString()));
        var cards = jdbc.sql("""
                UPDATE credit_card SET limit_review_branch_id = :destination, limit_review_relocation_id = :relocation,
                    limit_review_decommission_id = NULL, version = version + 1
                WHERE customer_id = :owner AND coalesce(limit_review_branch_id, issuance_branch_id) = :source
                    AND status IN ('ISSUED', 'ACTIVE', 'BLOCKED')
                RETURNING id
                """).param("destination", move.destinationBranchId()).param("relocation", move.relocationId())
                .param("owner", move.customerId()).param("source", move.sourceBranchId()).query(UUID.class).list();
        for (UUID card : cards) {
            jdbc.sql("""
                    UPDATE card_limit_request SET live_review_branch_id = :destination
                    WHERE credit_card_id = :card AND status = 'PENDING' AND valid_till > :now
                    RETURNING id
                    """).param("destination", move.destinationBranchId()).param("card", card).param("now", now)
                    .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                            "CREDIT_LIMIT_REVIEW_BRANCH_RELOCATED", "CARD_LIMIT_REQUEST", id.toString()));
        }
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void consolidate(BranchServicingRelocated move) {
        if (!move.cardReviews().isEmpty()) {
            jdbc.sql("""
                    UPDATE credit_card_application SET branch_id = :destination, review_relocation_id = NULL,
                        submitted_branch_snapshot = coalesce(submitted_branch_snapshot, branch_id),
                        review_decommission_id = :operation
                    WHERE id IN (:reviews) AND branch_id = :source
                    RETURNING id
                    """).param("destination", move.destinationBranchId()).param("operation", move.operationId())
                    .param("reviews", move.cardReviews()).param("source", move.sourceBranchId())
                    .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                            "CREDIT_CARD_APPLICATION_BRANCH_RELOCATED", "CREDIT_CARD_APPLICATION", id.toString()));
        }
        if (!move.cards().isEmpty()) {
            jdbc.sql("""
                    UPDATE credit_card SET limit_review_branch_id = :destination, limit_review_relocation_id = NULL,
                        limit_review_decommission_id = :operation, version = version + 1
                    WHERE id IN (:cards) AND coalesce(limit_review_branch_id, issuance_branch_id) = :source
                    """).param("destination", move.destinationBranchId()).param("operation", move.operationId())
                    .param("cards", move.cards()).param("source", move.sourceBranchId()).update();
        }
        if (!move.creditLimitReviews().isEmpty()) {
            jdbc.sql("""
                    UPDATE card_limit_request SET live_review_branch_id = :destination
                    WHERE id IN (:reviews) AND status = 'PENDING'
                    RETURNING id
                    """).param("destination", move.destinationBranchId()).param("reviews", move.creditLimitReviews())
                    .query(UUID.class).list().forEach(id -> audit.recordSystemEvent(
                            "CREDIT_LIMIT_REVIEW_BRANCH_RELOCATED", "CARD_LIMIT_REQUEST", id.toString()));
        }
    }
}
