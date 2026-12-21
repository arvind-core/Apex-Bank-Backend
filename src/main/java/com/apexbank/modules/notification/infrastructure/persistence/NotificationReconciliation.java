package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.modules.notification.application.NotificationText;
import com.apexbank.shared.notification.NotificationType;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class NotificationReconciliation {
    private static final String AFTER_CURSOR = """
            > (CAST(:transactionId AS xid8), :eventId)
            """;
    private static final String AUDIT = """
            SELECT a.communication_transaction_id::text AS transaction_id, a.id,
                a.communication_type AS type, a.communication_reference AS reference, a.branch_id AS branch,
                a.communication_audience AS audience, a.communication_subject AS subject
            FROM audit_log a
            WHERE a.communication_transaction_id IS NOT NULL
                AND (a.communication_type <> 'UPI_PIN_CHANGED'
                    OR a.action IN ('UPI_PIN_SETUP', 'UPI_PIN_CHANGE', 'UPI_PIN_RESET'))
                AND a.communication_transaction_id < pg_snapshot_xmin(pg_current_snapshot())
                AND (a.communication_transaction_id, a.id)
            """ + AFTER_CURSOR + "ORDER BY a.communication_transaction_id, a.id LIMIT 32";

    private static final String FINANCIAL = """
            SELECT f.recording_transaction_id::text AS transaction_id, f.id,
                CASE f.transaction_type
                    WHEN 'ACCOUNT_TRANSFER' THEN CASE WHEN f.status = 'SUCCESS' THEN 'TRANSACTION_SUCCESS' ELSE 'TRANSACTION_FAILED' END
                    WHEN 'DEBIT_CARD_PURCHASE' THEN CASE WHEN f.status = 'SUCCESS' THEN 'CARD_PURCHASE_SUCCEEDED' ELSE 'CARD_PURCHASE_FAILED' END
                    WHEN 'CREDIT_CARD_PURCHASE' THEN CASE WHEN f.status = 'SUCCESS' THEN 'CARD_PURCHASE_SUCCEEDED' ELSE 'CARD_PURCHASE_FAILED' END
                    WHEN 'CREDIT_CARD_PAYMENT' THEN CASE WHEN f.status = 'SUCCESS' THEN 'CARD_PAYMENT_SUCCEEDED' ELSE 'CARD_PAYMENT_FAILED' END
                    WHEN 'LOAN_PAYMENT' THEN 'LOAN_PAYMENT_SUCCEEDED'
                END AS type, f.id AS reference, NULL::uuid AS branch,
                'FINANCIAL' AS audience, NULL::uuid AS subject
            FROM financial_transaction f
            WHERE f.transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'LOAN_PAYMENT')
                AND (f.transaction_type <> 'LOAN_PAYMENT' OR f.status = 'SUCCESS')
                AND f.recording_transaction_id < pg_snapshot_xmin(pg_current_snapshot())
                AND (f.recording_transaction_id, f.id)
            """ + AFTER_CURSOR + "ORDER BY f.recording_transaction_id, f.id LIMIT 32";

    private static final String AUDIENCE = """
            SELECT u.id AS recipient_id, NULL::uuid AS branch_id
            FROM user_account u WHERE :kind = 'USER' AND u.id = CAST(:subject AS uuid)
            UNION ALL
            SELECT c.user_account_id, NULL::uuid FROM customer c WHERE :kind = 'CUSTOMER' AND c.id = CAST(:subject AS uuid)
            UNION ALL
            SELECT u.id, NULL::uuid FROM user_account u
            WHERE :kind = 'ADMINS_AND_BRANCH_MANAGER' AND u.role = 'ADMIN' AND u.status = 'ACTIVE'
            UNION ALL
            SELECT e.user_account_id, CAST(:branch AS uuid)
            FROM employee e WHERE :kind = 'ADMINS_AND_BRANCH_MANAGER' AND e.id = CAST(:subject AS uuid)
            """;

    private static final String FINANCIAL_AUDIENCE = """
            SELECT DISTINCT c.user_account_id AS recipient_id, NULL::uuid AS branch_id
            FROM financial_transaction f
            CROSS JOIN LATERAL (
                SELECT p.customer_id FROM transaction_party p
                WHERE p.financial_transaction_id = f.id AND p.transfer_role IS NOT NULL
                    AND (f.status = 'SUCCESS' OR p.transfer_role = 'SOURCE')
                UNION ALL
                SELECT f.credit_card_customer_id WHERE f.transaction_type IN ('CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT')
                UNION ALL
                SELECT a.customer_id FROM account a WHERE f.transaction_type = 'DEBIT_CARD_PURCHASE' AND a.id = f.purchase_account_id
                UNION ALL
                SELECT p.customer_id FROM loan_payment p WHERE p.financial_transaction_id = f.id
            ) participant JOIN customer c ON c.id = participant.customer_id
            WHERE f.id = :eventId AND (f.transaction_type <> 'ACCOUNT_TRANSFER' OR NOT EXISTS (
                SELECT 1 FROM audit_log a WHERE a.communication_transaction_id = f.recording_transaction_id
                    AND a.communication_type IN ('SCHEDULE_SUCCEEDED', 'SCHEDULE_FAILED')
                    AND a.communication_subject = c.user_account_id
            ))
            """;

    private final JdbcClient jdbc;

    public enum Source { AUDIT, FINANCIAL }

    /**
     * A batch holds one cursor lock and commits its checkpoint with the generated notices.
     * The snapshot's xmin prevents a late commit from appearing behind an advanced cursor.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public int runBatch(Source source) {
        var cursor = jdbc.sql("""
                SELECT recording_transaction_id::text, event_id FROM notification_reconciliation_cursor
                WHERE source = :source FOR UPDATE SKIP LOCKED
                """).param("source", source.name())
                .query((row, index) -> new Cursor(row.getString(1), row.getObject(2, UUID.class))).optional();
        if (cursor.isEmpty()) {
            return 0;
        }

        var outcomes = jdbc.sql(source == Source.AUDIT ? AUDIT : FINANCIAL)
                .param("transactionId", cursor.get().transactionId()).param("eventId", cursor.get().eventId())
                .query((row, index) -> new Outcome(row.getString("transaction_id"), row.getObject("id", UUID.class),
                        NotificationType.valueOf(row.getString("type")), row.getObject("reference", UUID.class),
                        row.getObject("branch", UUID.class), row.getString("audience"), row.getObject("subject", UUID.class)))
                .list();
        if (!outcomes.isEmpty()) {
            for (Outcome outcome : outcomes) {
                materialize(source, outcome);
            }
            var last = outcomes.getLast();
            jdbc.sql("""
                    UPDATE notification_reconciliation_cursor
                    SET recording_transaction_id = CAST(:transactionId AS xid8), event_id = :event
                    WHERE source = :source
                    """).param("source", source.name()).param("transactionId", last.transactionId())
                    .param("event", last.id()).update();
        }
        return outcomes.size();
    }

    private void materialize(Source source, Outcome event) {
        var text = NotificationText.forType(event.type());
        var statement = jdbc.sql("""
                WITH audience AS (%s), recipients AS (
                    SELECT a.recipient_id, a.branch_id, u.role,
                        coalesce(c.notification_email_revision, e.notification_email_revision) AS email_revision,
                        c.notification_telegram_revision AS telegram_revision,
                        coalesce(p.marketing_email_enabled, false) AS marketing_email,
                        coalesce(p.non_critical_telegram_enabled, false) AND c.telegram_chat_id IS NOT NULL AS telegram
                    FROM audience a
                    JOIN user_account u ON u.id = a.recipient_id
                    LEFT JOIN customer c ON c.user_account_id = u.id
                    LEFT JOIN employee e ON e.user_account_id = u.id
                    LEFT JOIN customer_preferences p ON p.customer_id = c.id
                    WHERE (%s) AND (a.branch_id IS NULL OR EXISTS (
                        SELECT 1 FROM branch_manager_assignment b WHERE b.branch_id = a.branch_id
                            AND b.status = 'ACTIVE' AND b.manager_id = e.id
                    ))
                ), created AS (
                    INSERT INTO notification (id, event_id, recipient_id, category, type, priority, title, message,
                        deep_link, reference_type, reference_id, branch_id, created_at, valid_until)
                    SELECT gen_random_uuid(), :eventId, r.recipient_id, :category, :type, :priority, :title, :message,
                        CASE WHEN :type IN ('FUNDING_REQUEST_PENDING', 'FUNDING_REQUEST_RESOLVED') THEN
                            CASE WHEN r.role = 'MANAGER' THEN '/manager/branch-funding-requests'
                                 ELSE '/admin/branch-funding-requests' END
                            ELSE :link END,
                        CASE WHEN :type IN ('FUNDING_REQUEST_PENDING', 'FUNDING_REQUEST_RESOLVED')
                            THEN 'BRANCH_FUNDING_REQUEST' ELSE 'BUSINESS_OUTCOME' END,
                        :reference, r.branch_id, transaction_timestamp(), transaction_timestamp() + interval '24 hours' *
                            coalesce((SELECT notification_retention_days FROM bank_configuration WHERE id = 1), 10)
                    FROM recipients r
                    WHERE :type <> 'FUNDING_REQUEST_PENDING' OR EXISTS (
                        SELECT 1 FROM branch_funding_request f WHERE f.id = :reference AND f.status = 'PENDING')
                    ON CONFLICT (event_id, recipient_id, type) DO NOTHING
                    RETURNING id, recipient_id
                )
                INSERT INTO notification_delivery (id, notification_id, channel, destination_revision, due_at)
                SELECT gen_random_uuid(), n.id, d.channel, d.revision, transaction_timestamp()
                FROM created n JOIN recipients r ON r.recipient_id = n.recipient_id
                CROSS JOIN LATERAL (
                    SELECT 'EMAIL' AS channel, r.email_revision AS revision
                    WHERE :category IN ('SECURITY', 'FINANCIAL') OR (:category = 'MARKETING' AND r.marketing_email)
                    UNION ALL
                    SELECT 'TELEGRAM', r.telegram_revision
                    WHERE :type = 'TELEGRAM_LINKED' AND r.telegram AND r.telegram_revision = :reference
                ) d
                """.formatted(source == Source.AUDIT ? AUDIENCE : FINANCIAL_AUDIENCE,
                        NotificationDeliveryStore.ELIGIBLE_RECIPIENT))
                .param("eventId", event.id()).param("type", event.type().name()).param("reference", event.reference())
                .param("category", text.category()).param("priority", text.priority().name()).param("title", text.title())
                .param("message", text.body()).param("link", text.link(), java.sql.Types.VARCHAR);
        if (source == Source.AUDIT) {
            statement.param("kind", event.audience()).param("subject", event.subject(), java.sql.Types.OTHER)
                    .param("branch", event.branch(), java.sql.Types.OTHER);
        }
        statement.update();
    }

    private record Cursor(String transactionId, UUID eventId) {}
    private record Outcome(String transactionId, UUID id, NotificationType type, UUID reference, UUID branch,
                           String audience, UUID subject) {}
}
