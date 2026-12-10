package com.apexbank.shared.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.Set;
import java.util.regex.Pattern;

/** Fail closed for known JDBC error/connection-diagnostic logger categories. */
public final class SafeDatabaseLogFilter extends Filter<ILoggingEvent> {

    private static final Pattern SQL_STATE = Pattern.compile(
            "HHH000247: ErrorCode: -?[0-9]{1,10}, SQLState: [A-Z0-9]{5}");
    private static final Pattern UNIQUE = Pattern.compile(
            "ERROR: duplicate key value violates unique constraint \"([a-z0-9_]{1,63})\"");
    private static final Pattern CHECK = Pattern.compile(
            "ERROR: new row for relation \"([a-z0-9_]{1,63})\" violates check constraint \"([a-z0-9_]{1,63})\"");
    private static final Pattern FOREIGN_KEY = Pattern.compile(
            "ERROR: (?:insert or update|update or delete) on table \"([a-z0-9_]{1,63})\" violates foreign key constraint \"([a-z0-9_]{1,63})\"(?: on table \"([a-z0-9_]{1,63})\")?");
    private static final Set<String> TABLES = Set.of(
            "user_account", "employee", "audit_log", "otp_challenge",
            "bank_configuration", "customer", "customer_preferences", "trust_score",
            "trust_score_history", "upi", "idempotency_record");

    // Named constraints/unique indexes in the committed V1–V10 schema.
    private static final Set<String> CONSTRAINTS = Set.of(
            "pk_idempotency_record", "fk_idempotency_record_user_account", "uk_idempotency_record_scope",
            "chk_idempotency_record_ownership", "chk_idempotency_record_operation", "chk_idempotency_record_key_digest",
            "chk_idempotency_record_fingerprint", "chk_idempotency_record_state", "chk_idempotency_record_timestamp_order",
            "pk_user_account", "uk_user_account_login_id", "chk_user_account_login_id_not_blank",
            "chk_user_account_password_hash_not_blank", "chk_user_account_role", "chk_user_account_status",
            "pk_employee", "fk_employee_user_account", "uk_employee_user_account_id", "uk_employee_employee_number",
            "chk_employee_employee_number_not_blank", "chk_employee_full_name_not_blank", "chk_employee_email_not_blank",
            "chk_employee_status", "uk_employee_email_lower", "pk_audit_log", "chk_audit_log_actor_role",
            "chk_audit_log_actor_context", "chk_audit_log_action_not_blank", "chk_audit_log_entity_type_not_blank",
            "chk_audit_log_entity_id_not_blank", "pk_otp_challenge", "uk_otp_challenge_reference",
            "fk_otp_challenge_user_account", "chk_otp_challenge_purpose", "chk_otp_challenge_status",
            "chk_otp_challenge_user_context", "chk_otp_challenge_target_email", "chk_otp_challenge_code_hash_not_blank",
            "chk_otp_challenge_attempt_count", "chk_otp_challenge_state_timestamps", "chk_otp_challenge_timestamp_order",
            "chk_otp_challenge_synthetic_state", "chk_otp_challenge_context_payload", "chk_otp_challenge_registration_context",
            "chk_otp_challenge_request_fingerprint", "chk_otp_challenge_idempotency_key", "chk_otp_challenge_code_issuance_timestamps",
            "pk_bank_configuration", "chk_bank_configuration_singleton", "chk_bank_configuration_otp_length",
            "chk_bank_configuration_otp_validity", "chk_bank_configuration_otp_max_attempts", "chk_bank_configuration_otp_consumption",
            "chk_bank_configuration_otp_resend_cooldown", "chk_bank_configuration_timestamp_order", "uk_user_account_id_role",
            "pk_customer", "fk_customer_user_account", "uk_customer_user_account_id", "uk_customer_phone_number",
            "uk_customer_telegram_chat_id", "chk_customer_full_name_not_blank", "chk_customer_date_of_birth",
            "chk_customer_email", "chk_customer_phone_number", "chk_customer_address_line1_not_blank",
            "chk_customer_address_line2_not_blank", "chk_customer_city_not_blank", "chk_customer_state_not_blank",
            "chk_customer_postal_code_not_blank", "chk_customer_country", "chk_customer_profile_photo_not_blank",
            "chk_customer_nickname_not_blank", "chk_customer_timestamp_order", "uk_customer_email_lower",
            "pk_customer_preferences", "fk_customer_preferences_customer", "chk_customer_preferences_timestamp_order",
            "chk_bank_configuration_initial_trust_score", "pk_trust_score", "fk_trust_score_customer", "uk_trust_score_customer_id",
            "chk_trust_score_current_score", "chk_trust_score_timestamp_order", "pk_trust_score_history",
            "fk_trust_score_history_trust_score", "chk_trust_score_history_previous_score", "chk_trust_score_history_new_score",
            "chk_trust_score_history_reason_not_blank", "chk_trust_score_history_created_at", "uk_trust_score_history_initialization",
            "pk_upi", "fk_upi_customer", "uk_upi_address", "chk_upi_reserved_default_state", "chk_upi_address_format",
            "chk_upi_timestamp_order", "uk_upi_default_phone_customer",
            // Fixed names used by existing rollback/security integration tests.
            "chk_test_registration_completion", "chk_test_registration_insert", "chk_test_registration_audit",
            "chk_test_reject_initial_history", "test_reject_bootstrap_audit");

    @Override
    public FilterReply decide(ILoggingEvent event) {
        String logger = event.getLoggerName();
        if (logger == null) {
            return FilterReply.NEUTRAL;
        }
        if (logger.startsWith("org.hibernate.orm.connections.pooling")
                || logger.equals("org.flywaydb.core.FlywayExecutor")
                || logger.equals("io.lettuce.core.protocol.ConnectionWatchdog")) {
            return FilterReply.DENY;
        }
        if (!logger.startsWith("org.hibernate.orm.jdbc.error")
                && !logger.equals("org.hibernate.engine.jdbc.spi.SqlExceptionHelper")) {
            return FilterReply.NEUTRAL;
        }
        // No exception text, arbitrary key-value pairs or non-allowlisted diagnostic text.
        if (event.getThrowableProxy() != null
                || (event.getKeyValuePairs() != null && !event.getKeyValuePairs().isEmpty())) {
            return FilterReply.DENY;
        }
        String message = event.getFormattedMessage();
        if (message == null) {
            return FilterReply.DENY;
        }
        if (SQL_STATE.matcher(message).matches()) {
            return FilterReply.NEUTRAL;
        }
        var unique = UNIQUE.matcher(message);
        if (unique.matches() && CONSTRAINTS.contains(unique.group(1))) {
            return FilterReply.NEUTRAL;
        }
        var check = CHECK.matcher(message);
        if (check.matches() && TABLES.contains(check.group(1))
                && CONSTRAINTS.contains(check.group(2))) {
            return FilterReply.NEUTRAL;
        }
        var foreign = FOREIGN_KEY.matcher(message);
        if (foreign.matches() && TABLES.contains(foreign.group(1))
                && CONSTRAINTS.contains(foreign.group(2))
                && (foreign.group(3) == null || TABLES.contains(foreign.group(3)))) {
            return FilterReply.NEUTRAL;
        }
        return FilterReply.DENY;
    }
}
