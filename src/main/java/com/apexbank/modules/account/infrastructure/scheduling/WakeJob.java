package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import com.apexbank.shared.scheduling.RequestCleanupActivation;
import com.apexbank.modules.statement.domain.StatementTiming;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Hints for when to invoke the existing workers. Only the workers can authorize or claim work. */
enum WakeJob {
    STATEMENT_GENERATION("statement_request", """
            SELECT CASE WHEN attempts >= 3 THEN coalesce(lease_until, :at)
                ELSE greatest(lease_until, least(due_at, execution_deadline)) END
            FROM statement_request WHERE status IN ('REQUESTED','PROCESSING') AND artifact_id IS NULL
            """),
    STATEMENT_MAINTENANCE("statement_request statement_object statement_resend", """
            SELECT CASE WHEN email_state='SENDING' OR delivery_attempts >= 3 THEN coalesce(lease_until, :at)
                ELSE greatest(lease_until, least(due_at, execution_deadline)) END FROM statement_request
                WHERE status = 'PROCESSING' AND artifact_id IS NOT NULL
            UNION ALL SELECT CASE WHEN s.status='SENDING' THEN s.lease_until
                WHEN s.send_before <= s.due_at + interval '%d milliseconds' THEN :at
                WHEN o.state <> 'STORED' OR s.attempts >= 3 THEN s.send_before - interval '%d milliseconds'
                ELSE s.due_at END
                FROM statement_resend s JOIN statement_object o ON o.id=s.artifact_id WHERE s.status IN ('QUEUED','SENDING')
            UNION ALL SELECT greatest(delete_after, cleanup_until) FROM statement_object o
                WHERE state IN ('ABANDONED','STORED') AND delete_after IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM statement_resend s WHERE s.artifact_id=o.id AND s.status IN ('QUEUED','SENDING'))
            UNION ALL SELECT purge_after FROM statement_request r WHERE purge_after IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM statement_object o WHERE o.request_id=r.id AND state <> 'DELETED')
                AND NOT EXISTS (SELECT 1 FROM statement_resend s WHERE s.request_id=r.id AND s.status IN ('QUEUED','SENDING'))
            """.formatted(StatementTiming.DELIVERY_BUDGET_MILLIS, StatementTiming.DELIVERY_BUDGET_MILLIS)),
    RECOVERY_EMAIL("recovered_login_id_delivery otp_challenge", """
            SELECT d.next_attempt_at FROM recovered_login_id_delivery d JOIN otp_challenge c ON c.id=d.challenge_id
            WHERE ((:customer AND c.purpose='FORGOT_USER_ID')
                OR (:employee AND c.purpose='EMPLOYEE_FORGOT_USER_ID'))
                AND d.completed_at IS NULL AND (d.submission_started
                    OR (d.attempt_count < 3 AND d.expires_at > :at AND d.next_attempt_at < d.expires_at))
            """),
    AUTHENTICATION_CLEANUP("authentication_cleanup_schedule bank_configuration idempotency_record recovered_login_id_delivery otp_challenge employee_invitation",
            calendar("authentication", """
                    SELECT expires_at FROM idempotency_record UNION ALL SELECT expires_at FROM recovered_login_id_delivery
                    UNION ALL SELECT expires_at FROM otp_challenge UNION ALL SELECT expires_at FROM employee_invitation
                    """)),
    REQUEST_CLEANUP("request_cleanup_schedule bank_configuration money_request account_closure_request branch_transfer_request customer_profile_change_request payment_quote",
            calendar("request", """
                    SELECT valid_till FROM money_request UNION ALL SELECT valid_till FROM account_closure_request
                    UNION ALL SELECT valid_till FROM branch_transfer_request
                        WHERE status IN ('PENDING_CURRENT_BRANCH_APPROVAL','PENDING_DESTINATION_BRANCH_APPROVAL')
                    UNION ALL SELECT valid_till FROM customer_profile_change_request WHERE status='PENDING'
                    UNION ALL SELECT expires_at FROM payment_quote
                    """)),
    PROFILE_CHANGE_EXPIRY("customer_profile_change_request",
            "SELECT valid_till FROM customer_profile_change_request WHERE status='PENDING'"),
    PROFILE_PHOTO_CLEANUP("profile_photo_object customer", """
            SELECT due_at FROM profile_photo_object o WHERE state <> 'ACTIVE'
            AND NOT EXISTS (SELECT 1 FROM customer WHERE profile_photo_object_key='profile-photos/' || o.revision::text)
            """),
    MANAGER_DEACTIVATION("employee", """
            SELECT deactivation_scheduled_at FROM employee
            WHERE status='DEACTIVATION_SCHEDULED' AND deactivation_schedule_id IS NOT NULL
            """),
    ACCOUNT_EXPIRY("account", """
            SELECT suspended_until FROM account WHERE status='SUSPENDED'
            UNION ALL SELECT closure_cooling_ends_at FROM account WHERE status='CLOSURE_COOLING'
            """),
    BRANCH_TRANSFER_EXECUTION("branch_transfer_request", """
            SELECT scheduled_at, scheduled_at FROM branch_transfer_request WHERE status IN ('SCHEDULED','PROCESSING')
            """),
    BRANCH_DECOMMISSION_EXECUTION("branch_decommission", """
            SELECT greatest(scheduled_at,lease_until), scheduled_at FROM branch_decommission WHERE status IN ('SCHEDULED','PROCESSING')
            """),
    LOAN_APPLICATION_EXPIRY("loan_application", """
            SELECT coalesce(offer_valid_till,valid_till) FROM loan_application WHERE status IN ('PENDING_REVIEW','OFFER_PENDING')
            """),
    LOAN_ORIGINATION_RECOVERY("loan_application", """
            SELECT next_origination_attempt_at FROM loan_application WHERE status='ACCEPTED_AWAITING_FUNDS'
            """),
    LOAN_COLLECTION("loan_collection_slot loan_emi", """
            SELECT opens_at FROM loan_collection_slot WHERE outcome IS NULL
            UNION ALL SELECT (due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata' FROM loan_emi WHERE status='PENDING'
            """),
    DEBIT_CARD_EXPIRY("debit_card", "SELECT expires_at FROM debit_card WHERE status IN ('ISSUED','ACTIVE','BLOCKED')"),
    CREDIT_CARD_MAINTENANCE("credit_card credit_card_application credit_card_billing_cycle credit_card_reward_lot card_limit_request", """
            SELECT expires_at FROM credit_card WHERE status IN ('ISSUED','ACTIVE','BLOCKED')
            UNION ALL SELECT valid_till FROM credit_card_application WHERE status IN ('APPLICATION','EXPIRED')
            UNION ALL SELECT valid_till FROM card_limit_request WHERE credit_card_id IS NOT NULL AND status IN ('PENDING','EXPIRED')
            UNION ALL SELECT expires_at FROM credit_card_reward_lot WHERE remaining_points > 0
            UNION ALL SELECT cycle_end_date::timestamp AT TIME ZONE 'Asia/Kolkata'
                FROM credit_card_billing_cycle b JOIN credit_card c ON c.id=b.credit_card_id
                WHERE c.status <> 'CLOSED' AND b.status='OPEN'
            UNION ALL SELECT due_date::timestamp AT TIME ZONE 'Asia/Kolkata'
                FROM credit_card_billing_cycle b JOIN credit_card c ON c.id=b.credit_card_id
                WHERE c.status <> 'CLOSED' AND b.billed_at IS NOT NULL AND automatic_payment_attempted_at IS NULL
            UNION ALL SELECT (due_date+1)::timestamp AT TIME ZONE 'Asia/Kolkata'
                FROM credit_card_billing_cycle b JOIN credit_card c ON c.id=b.credit_card_id
                WHERE closed_score_pending OR (c.status <> 'CLOSED' AND billed_at IS NOT NULL AND assessed_at IS NULL)
            """),
    SCHEDULED_PAYMENT_RECOVERY("scheduled_payment scheduled_payment_sync", """
            SELECT greatest(p.scheduled_at,s.execution_retry_at) FROM scheduled_payment p
                LEFT JOIN scheduled_payment_sync s ON s.scheduled_payment_id=p.id WHERE p.status='SCHEDULED'
            UNION ALL SELECT CASE
                WHEN synchronized_at IS NULL THEN greatest(next_attempt_at,lease_until)
                WHEN desired_state='ABSENT' AND synchronized_at < execution_deadline + interval '15 minutes'
                    THEN greatest(execution_deadline + interval '15 minutes',next_attempt_at,lease_until)
                WHEN desired_state='ABSENT' THEN synchronized_at + interval '7 days 1 microsecond' END
                FROM scheduled_payment_sync WHERE desired_state='ABSENT' OR scheduled_at > :at
            """),
    AUDIT_EXPORT("audit_export", """
            SELECT CASE WHEN status='PENDING' THEN least(expires_at,coalesce(lease_until,:at)) ELSE expires_at END FROM audit_export
            """),
    NOTIFICATION_RECONCILIATION("audit_log financial_transaction notification_reconciliation_cursor", """
            SELECT CAST(:at AS timestamptz) WHERE EXISTS (
                SELECT 1 FROM audit_log a JOIN notification_reconciliation_cursor c ON c.source='AUDIT'
                WHERE a.communication_transaction_id IS NOT NULL
                AND (a.communication_type <> 'UPI_PIN_CHANGED' OR a.action IN ('UPI_PIN_SETUP','UPI_PIN_CHANGE','UPI_PIN_RESET'))
                AND (a.communication_transaction_id,a.id) > (c.recording_transaction_id,c.event_id)
            ) OR EXISTS (
                SELECT 1 FROM financial_transaction f JOIN notification_reconciliation_cursor c ON c.source='FINANCIAL'
                WHERE f.transaction_type IN ('ACCOUNT_TRANSFER','DEBIT_CARD_PURCHASE','CREDIT_CARD_PURCHASE','CREDIT_CARD_PAYMENT','LOAN_PAYMENT')
                AND (f.transaction_type <> 'LOAN_PAYMENT' OR f.status='SUCCESS')
                AND (f.recording_transaction_id,f.id) > (c.recording_transaction_id,c.event_id)
            )
            """),
    NOTIFICATION_PUBLICATION("notification_delivery", publication("EMAIL")),
    TELEGRAM_PUBLICATION("notification_delivery", publication("TELEGRAM")),
    NOTIFICATION_CLEANUP("notification_cleanup_schedule notification telegram_link_challenge branch_funding_request bank_configuration user_account", """
            SELECT greatest(deadline,last_completed_at + make_interval(hours => coalesce(
                (SELECT notification_cleanup_interval_hours FROM bank_configuration WHERE id=1),24)))
            FROM notification_cleanup_schedule CROSS JOIN (
                SELECT valid_until FROM notification n WHERE NOT (n.type='FUNDING_REQUEST_PENDING'
                    AND EXISTS (SELECT 1 FROM branch_funding_request f WHERE f.id=n.reference_id AND f.status='PENDING')
                    AND EXISTS (SELECT 1 FROM user_account u WHERE u.id=n.recipient_id AND u.role='ADMIN'))
                UNION ALL SELECT expires_at FROM telegram_link_challenge
            ) candidates(deadline)
            """);

    private final List<String> sources;
    private final String candidates;

    WakeJob(String tables, String candidates) {
        this.sources = List.of(tables.split(" "));
        this.candidates = candidates;
    }

    boolean changed(Set<String> tables) {
        return sources.stream().anyMatch(tables::contains);
    }

    boolean optionalRegistration() {
        return switch (this) {
            case NOTIFICATION_RECONCILIATION, NOTIFICATION_PUBLICATION, TELEGRAM_PUBLICATION, NOTIFICATION_CLEANUP -> true;
            default -> false;
        };
    }

    List<String> sourceTables() {
        return sources;
    }

    boolean applicable(Environment environment) {
        return switch (this) {
            case RECOVERY_EMAIL -> MaintenanceRequested.customerRecoveryEnabled(environment)
                    || MaintenanceRequested.employeeRecoveryEnabled(environment);
            case PROFILE_CHANGE_EXPIRY -> !RequestCleanupActivation.enabled(environment);
            case REQUEST_CLEANUP -> RequestCleanupActivation.enabled(environment);
            default -> true;
        };
    }

    boolean dependenciesEnabled(Environment env) {
        if (!applicable(env)) {
            return false;
        }
        var flags = switch (this) {
            case STATEMENT_GENERATION -> List.of("statement.generation-enabled", "statement.storage-enabled", "customer.profile.r2.enabled");
            case STATEMENT_MAINTENANCE -> List.of("statement.delivery-enabled", "statement.cleanup-enabled",
                    "statement.storage-enabled", "customer.profile.r2.enabled");
            case AUTHENTICATION_CLEANUP -> List.of("auth.cleanup-enabled");
            case PROFILE_PHOTO_CLEANUP -> List.of("customer.profile.photo-cleanup-enabled", "customer.profile.r2.enabled");
            case SCHEDULED_PAYMENT_RECOVERY -> List.of("scheduling.aws.enabled");
            case AUDIT_EXPORT -> List.of("audit.export-worker-enabled");
            case NOTIFICATION_RECONCILIATION -> List.of("notification.reconciliation-enabled");
            case NOTIFICATION_CLEANUP -> List.of("notification.cleanup-enabled");
            case NOTIFICATION_PUBLICATION -> List.of("notification.delivery-enabled",
                    "notification.push.enabled");
            case TELEGRAM_PUBLICATION -> List.of("notification.delivery-enabled", "notification.telegram-delivery-enabled",
                    "notification.push.enabled");
            default -> List.<String>of();
        };
        return flags.stream().allMatch(flag -> env.getProperty("apexbank." + flag, Boolean.class, false));
    }

    record Deadline(Instant due, Instant slot) {}

    Optional<Deadline> next(JdbcClient jdbc, Instant now, Environment environment) {
        return next(jdbc, now, null, false, environment);
    }

    Optional<Deadline> nextFuture(JdbcClient jdbc, Instant now, Environment environment) {
        return next(jdbc, now, null, true, environment);
    }

    Optional<Deadline> nextForSlot(JdbcClient jdbc, Instant now, Instant slot, Environment environment) {
        return next(jdbc, now, slot, false, environment);
    }

    private Optional<Deadline> next(JdbcClient jdbc, Instant now, Instant slot, boolean future, Environment environment) {
        boolean branch = this == BRANCH_TRANSFER_EXECUTION || this == BRANCH_DECOMMISSION_EXECUTION;
        String sql = branch ? "SELECT due, slot FROM (" + candidates + ") work(due,slot)"
                : "SELECT due, NULL::timestamptz AS slot FROM (" + candidates + ") work(due)";
        sql += " WHERE due IS NOT NULL" + (future ? " AND due > :at" : "") + (slot == null ? "" : " AND slot=:slot");
        var query = jdbc.sql(sql + " ORDER BY due,slot LIMIT 1");
        if (sql.contains(":at")) {
            query = query.param("at", now.atOffset(ZoneOffset.UTC));
        }
        if (slot != null) {
            query = query.param("slot", slot.atOffset(ZoneOffset.UTC));
        }
        if (this == RECOVERY_EMAIL) {
            query = query.param("customer", MaintenanceRequested.customerRecoveryEnabled(environment))
                    .param("employee", MaintenanceRequested.employeeRecoveryEnabled(environment));
        }
        return query.query((row, index) -> new Deadline(row.getObject(1, OffsetDateTime.class).toInstant(),
                branch ? row.getObject(2, OffsetDateTime.class).toInstant() : null)).optional();
    }

    private static String publication(String channel) {
        return "SELECT due_at FROM notification_delivery WHERE channel='" + channel
                + "' AND status IN ('READY','PUBLISHING','QUEUED','SENDING')";
    }

    private static String calendar(String family, String rows) {
        // Retain the worker's last completed date and policy interval, even across idle days.
        return """
                SELECT CASE WHEN active_slot IS NOT NULL THEN :at
                    WHEN anchor <= :at AND expiry <= :at THEN :at ELSE
                    anchor + make_interval(days => period * greatest(0,
                        ceil(extract(epoch FROM (expiry - anchor)) / (86400 * period))::int)) END
                FROM (
                    SELECT s.active_slot, c.%1$s_cleanup_interval_days AS period,
                        ((coalesce(s.last_completed_slot + c.%1$s_cleanup_interval_days,
                           (CAST(:at AS timestamptz) AT TIME ZONE 'Asia/Kolkata')::date))
                           + make_time(c.%1$s_cleanup_hour_ist,0,0)) AT TIME ZONE 'Asia/Kolkata' AS anchor,
                        (SELECT min(deadline) FROM (%2$s) work(deadline)) AS expiry
                    FROM %1$s_cleanup_schedule s JOIN bank_configuration c ON c.id=s.id
                ) slots WHERE active_slot IS NOT NULL OR expiry IS NOT NULL
                """.formatted(family, rows);
    }
}
