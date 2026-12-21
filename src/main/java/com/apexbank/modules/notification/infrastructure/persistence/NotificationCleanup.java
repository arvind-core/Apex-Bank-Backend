package com.apexbank.modules.notification.infrastructure.persistence;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class NotificationCleanup {
    private static final int LIMIT = 250;
    private final JdbcClient jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public int runDueBatch() {
        boolean due = jdbc.sql("""
                SELECT s.id FROM notification_cleanup_schedule s WHERE s.id = 1 AND (
                    s.last_completed_at IS NULL OR s.last_completed_at + make_interval(hours => coalesce(
                        (SELECT notification_cleanup_interval_hours FROM bank_configuration WHERE id = 1), 24))
                    <= statement_timestamp()
                ) FOR UPDATE SKIP LOCKED
                """).query(Integer.class).optional().isPresent();
        if (!due) {
            return 0;
        }

        int deleted = jdbc.sql("""
                WITH expired AS (
                    SELECT n.id FROM notification n WHERE n.valid_until <= statement_timestamp()
                    AND NOT ((%s) AND EXISTS (SELECT 1 FROM user_account u WHERE u.id = n.recipient_id AND u.role = 'ADMIN'))
                    ORDER BY n.valid_until, n.id LIMIT :limit
                ), locked AS (
                    SELECT n.id FROM notification n JOIN expired ON expired.id = n.id
                    ORDER BY n.id FOR UPDATE OF n
                )
                DELETE FROM notification n USING locked WHERE n.id = locked.id
                """.formatted(NotificationInboxStore.PINNED)).param("limit", LIMIT).update();
        int expiredChallenges = jdbc.sql("""
                WITH expired AS (
                    SELECT id FROM telegram_link_challenge WHERE expires_at <= statement_timestamp()
                    ORDER BY expires_at, id LIMIT :limit FOR UPDATE SKIP LOCKED
                )
                DELETE FROM telegram_link_challenge c USING expired WHERE c.id = expired.id
                """).param("limit", LIMIT).update();
        if (deleted < LIMIT && expiredChallenges < LIMIT) {
            jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at = statement_timestamp() WHERE id = 1").update();
        }
        return deleted;
    }
}
