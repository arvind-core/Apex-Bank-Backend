package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.application.AuditRecorder;
import java.time.Instant;
import java.time.ZoneOffset;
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
public class RouteProfileChangeReviews {
    private final JdbcClient jdbc;
    private final AuditRecorder audit;

    /** The transfer holds the branch, customer and account cohort locks. */
    public void relocateLastAccount(UUID owner, UUID source, UUID destination, UUID relocation, Instant at) {
        var moved = jdbc.sql("""
                UPDATE customer_profile_change_request
                SET branch_id = :destination, review_relocation_id = :relocation, review_decommission_id = NULL
                WHERE customer_id = :owner AND branch_id = :source AND status = 'PENDING' AND valid_till > :at
                RETURNING id
                """).param("destination", destination).param("relocation", relocation).param("owner", owner)
                .param("source", source).param("at", at.atOffset(ZoneOffset.UTC)).query(UUID.class).list();
        record(moved);
    }

    /** The consolidation holds both branches, all affected owners and the bounded review work set. */
    public void consolidate(List<UUID> reviews, UUID source, UUID destination, UUID decommission) {
        if (reviews.isEmpty()) {
            return;
        }
        var moved = jdbc.sql("""
                UPDATE customer_profile_change_request
                SET branch_id = :destination, review_decommission_id = :operation, review_relocation_id = NULL
                WHERE id IN (:reviews) AND branch_id = :source AND status = 'PENDING'
                RETURNING id
                """).param("destination", destination).param("operation", decommission)
                .param("reviews", reviews).param("source", source).query(UUID.class).list();
        if (moved.size() != reviews.size()) {
            throw new IllegalStateException("Locked profile review scope changed during consolidation.");
        }
        record(moved);
    }

    private void record(List<UUID> moved) {
        for (UUID id : moved) {
            audit.recordSystemEvent("CUSTOMER_PROFILE_CHANGE_REROUTED", CustomerProfileChanges.ENTITY, id.toString());
        }
    }
}
