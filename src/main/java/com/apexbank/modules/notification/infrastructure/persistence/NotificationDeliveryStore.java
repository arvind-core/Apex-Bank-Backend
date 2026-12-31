package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Outcome;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
public class NotificationDeliveryStore {
    private static final RowMapper<Receipt> RECEIPT = (row, index) ->
            new Receipt(row.getObject("id", UUID.class), row.getObject("lease_owner", UUID.class));

    private static final String DUE = """
            d.channel = :channel AND d.due_at <= statement_timestamp()
                AND d.status IN ('READY', 'PUBLISHING', 'QUEUED', 'SENDING')
            """;
    private static final String OWNED = """
            d.id = :id AND d.channel = :channel AND d.lease_owner = :owner AND d.due_at > statement_timestamp()
            """;
    static final String ELIGIBLE_RECIPIENT = """
            u.status = 'ACTIVE' AND (
                (u.role = 'CUSTOMER' AND c.id IS NOT NULL AND e.id IS NULL)
                OR (u.role IN ('MANAGER', 'ADMIN') AND c.id IS NULL AND
                    (e.status = 'ACTIVE' AND e.deactivation_scheduled_at IS NULL
                     OR u.role = 'MANAGER' AND e.status = 'DEACTIVATION_SCHEDULED'
                        AND e.deactivation_scheduled_at > statement_timestamp()))
            )
            """;
    static final String RECIPIENT_JOINS = """
            JOIN user_account u ON u.id = n.recipient_id
            LEFT JOIN customer c ON c.user_account_id = u.id
            LEFT JOIN employee e ON e.user_account_id = u.id
            LEFT JOIN customer_preferences p ON p.customer_id = c.id
            """;

    private final JdbcClient jdbc;

    public void expireExhausted(Channel channel, boolean publishing) {
        jdbc.sql("""
                WITH exhausted AS (
                    SELECT d.id FROM notification_delivery d WHERE
                """ + DUE + """
                        AND (d.submission_started OR d.attempt_count = 3 OR (:publishing AND d.publication_count = 5))
                    ORDER BY d.due_at, d.id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE notification_delivery d
                SET status = 'FAILED', acceptance_uncertain = d.acceptance_uncertain OR d.submission_started,
                    submission_started = false, lease_owner = NULL,
                    failure_code = CASE WHEN d.submission_started THEN 'ACCEPTANCE_UNKNOWN' ELSE 'RETRIES_EXHAUSTED' END
                FROM exhausted WHERE d.id = exhausted.id
                """).param("channel", channel.name()).param("publishing", publishing).update();
    }

    public Optional<Receipt> claim(Channel channel, boolean publishing) {
        return jdbc.sql("""
                WITH candidate AS (
                    SELECT d.id FROM notification_delivery d WHERE
                """ + DUE + """
                        AND NOT d.submission_started AND d.attempt_count < 3 AND (NOT :publishing OR d.publication_count < 5)
                    ORDER BY d.due_at, d.id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE notification_delivery d
                SET status = CASE WHEN :publishing THEN 'PUBLISHING' ELSE 'SENDING' END,
                    publication_count = d.publication_count + CASE WHEN :publishing THEN 1 ELSE 0 END,
                    attempt_count = d.attempt_count + CASE WHEN :publishing THEN 0 ELSE 1 END,
                    last_attempt_at = CASE WHEN :publishing THEN d.last_attempt_at ELSE statement_timestamp() END,
                    lease_owner = gen_random_uuid(), due_at = statement_timestamp() + interval '1 minute',
                    failure_code = CASE WHEN d.status = 'SENDING' THEN 'LEASE_EXPIRED' ELSE d.failure_code END
                FROM candidate WHERE d.id = candidate.id
                RETURNING d.id, d.lease_owner
                """).param("channel", channel.name()).param("publishing", publishing).query(RECEIPT).optional();
    }

    public void completePublication(Channel channel, Receipt receipt, boolean accepted) {
        owned("""
                UPDATE notification_delivery d
                SET status = CASE WHEN :accepted THEN 'QUEUED' WHEN d.publication_count = 5 THEN 'FAILED' ELSE 'READY' END,
                    due_at = statement_timestamp() + CASE WHEN :accepted THEN interval '3 minutes'
                        ELSE interval '30 seconds' * d.publication_count END,
                    lease_owner = CASE WHEN :accepted THEN d.lease_owner END,
                    failure_code = CASE WHEN NOT :accepted THEN 'PUBLICATION_UNCONFIRMED' END
                WHERE d.status = 'PUBLISHING' AND
                """ + OWNED, channel, receipt).param("accepted", accepted).update();
    }

    public Optional<Receipt> claimReceipt(Channel channel, Receipt receipt) {
        return owned("""
                UPDATE notification_delivery d
                SET status = 'SENDING', attempt_count = d.attempt_count + 1, last_attempt_at = statement_timestamp(),
                    lease_owner = gen_random_uuid(), due_at = statement_timestamp() + interval '1 minute'
                WHERE d.status IN ('PUBLISHING', 'QUEUED') AND d.attempt_count < 3 AND
                """ + OWNED + " RETURNING d.id, d.lease_owner", channel, receipt).query(RECEIPT).optional();
    }

    public Optional<Destination> beginSubmission(Channel channel, Receipt receipt) {
        return owned("""
                WITH eligible AS (
                SELECT d.id, CASE WHEN d.channel = 'EMAIL' THEN coalesce(c.email, e.email) END AS email,
                    CASE WHEN d.channel = 'TELEGRAM' THEN c.telegram_chat_id END AS telegram_chat_id,
                    n.title, n.message, n.valid_until
                FROM notification_delivery d JOIN notification n ON n.id = d.notification_id
                """ + RECIPIENT_JOINS + """
                WHERE d.status = 'SENDING' AND NOT d.submission_started AND n.valid_until > statement_timestamp()
                    AND (n.type <> 'UPI_PIN_CHANGED' OR NOT EXISTS (
                        SELECT 1 FROM audit_log a WHERE a.id = n.event_id
                            AND a.communication_type = 'UPI_PIN_CHANGED'
                            AND a.action IN ('UPI_PIN_ATTEMPT_FAILED', 'UPI_PIN_TEMPORARILY_BLOCKED')
                    ))
                    AND (n.type <> 'FUNDING_REQUEST_PENDING' OR (%s))
                    AND (u.role <> 'MANAGER' OR (%s))
                    AND (%s)
                    AND (
                        d.channel = 'EMAIL' AND d.destination_revision = coalesce(c.notification_email_revision, e.notification_email_revision)
                            AND (n.category <> 'MARKETING' OR p.marketing_email_enabled)
                        OR d.channel = 'TELEGRAM' AND d.destination_revision = c.notification_telegram_revision
                            AND c.telegram_chat_id IS NOT NULL AND p.non_critical_telegram_enabled AND n.type = 'TELEGRAM_LINKED'
                    ) AND
                """.formatted(NotificationInboxStore.PINNED, NotificationInboxStore.BRANCH_SCOPE, ELIGIBLE_RECIPIENT)
                + OWNED + """
                )
                UPDATE notification_delivery d SET submission_started = true
                FROM eligible e WHERE d.id = e.id AND d.status = 'SENDING' AND NOT d.submission_started AND
                """ + OWNED + " RETURNING e.email, e.telegram_chat_id, e.title, e.message, e.valid_until",
                channel, receipt).query((row, index) -> new Destination(
                        row.getString("email"), row.getObject("telegram_chat_id", Long.class),
                        row.getString("title"), row.getString("message"),
                        row.getObject("valid_until", java.time.OffsetDateTime.class).toInstant())).optional();
    }

    public void completeSend(Channel channel, Receipt receipt, Outcome outcome) {
        completeSend(channel, receipt, outcome, 0);
    }

    public void completeSend(Channel channel, Receipt receipt, Outcome outcome, long retryAfterSeconds) {
        owned("""
                UPDATE notification_delivery d
                SET status = CASE :outcome WHEN 'SENT' THEN 'SENT' WHEN 'SUPPRESSED' THEN 'SUPPRESSED'
                        WHEN 'REJECTED' THEN 'FAILED' WHEN 'UNKNOWN' THEN 'FAILED' ELSE CASE WHEN d.attempt_count = 3 THEN 'FAILED' ELSE 'READY' END END,
                    sent_at = CASE WHEN :outcome = 'SENT' THEN statement_timestamp() END,
                    acceptance_uncertain = d.acceptance_uncertain OR :outcome = 'UNKNOWN',
                    submission_started = false, lease_owner = NULL, due_at = statement_timestamp() + make_interval(secs =>
                        GREATEST(30 * d.attempt_count, :retryAfterSeconds)),
                    failure_code = CASE :outcome WHEN 'UNKNOWN' THEN 'ACCEPTANCE_UNKNOWN'
                        WHEN 'BUSY' THEN 'PROVIDER_BUSY' WHEN 'RETRYABLE_REFUSAL' THEN 'PROVIDER_REJECTED' WHEN 'SUPPRESSED' THEN 'NO_LONGER_ELIGIBLE'
                        WHEN 'REJECTED' THEN 'PROVIDER_REJECTED' WHEN 'THROTTLED' THEN 'PROVIDER_THROTTLED' END
                WHERE d.status = 'SENDING' AND
                """ + OWNED, channel, receipt).param("outcome", outcome.name()).param("retryAfterSeconds", retryAfterSeconds).update();
    }

    private JdbcClient.StatementSpec owned(String sql, Channel channel, Receipt receipt) {
        return jdbc.sql(sql).param("channel", channel.name()).param("id", receipt.deliveryId())
                .param("owner", receipt.leaseOwner());
    }

    public record Destination(String email, Long chatId, String title, String message, java.time.Instant validUntil) {
        @Override
        public String toString() {
            return "NotificationDestination[REDACTED]";
        }
    }
}
