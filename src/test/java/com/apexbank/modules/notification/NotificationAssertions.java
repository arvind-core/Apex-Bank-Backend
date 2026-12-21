package com.apexbank.modules.notification;

import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

public final class NotificationAssertions {
    private NotificationAssertions() {}

    public static void reconcile(NotificationReconciliation reconciliation, Source source) {
        for (int i = 0; i < 32; i++) {
            if (reconciliation.runBatch(source) < 32) {
                return;
            }
        }
        throw new AssertionError("Notification fixture backlog exceeded 1024 outcomes");
    }

    public static List<UUID> recipients(JdbcClient jdbc, NotificationType type, UUID reference) {
        return jdbc.sql("""
                SELECT recipient_id FROM notification WHERE type = :type AND reference_id = :reference
                """).param("type", type.name()).param("reference", reference).query(UUID.class).list();
    }

    public static void expect(JdbcClient jdbc, NotificationType type, UUID reference, UUID... recipients) {
        assertThat(recipients(jdbc, type, reference)).containsExactlyInAnyOrder(recipients);
    }

    public static void expectAuditEmail(JdbcClient jdbc, String action, NotificationType type, UUID reference,
            UUID recipient) {
        UUID event = jdbc.sql("""
                SELECT id FROM audit_log WHERE action = :action AND communication_type = :type
                    AND communication_reference = :reference
                """).param("action", action).param("type", type.name()).param("reference", reference)
                .query(UUID.class).single();
        expectEmail(jdbc, event, type, reference, recipient);
    }

    public static void expectEmail(JdbcClient jdbc, UUID event, NotificationType type, UUID reference,
            UUID... recipients) {
        expect(jdbc, type, reference, recipients);
        assertThat(jdbc.sql("""
                SELECT n.recipient_id || ':' || coalesce(d.channel, 'missing') FROM notification n
                LEFT JOIN notification_delivery d ON d.notification_id = n.id
                WHERE n.event_id = :event AND n.type = :type AND n.reference_id = :reference
                """).param("event", event).param("type", type.name()).param("reference", reference)
                .query(String.class).list())
                .containsExactlyInAnyOrder(java.util.Arrays.stream(recipients)
                        .map(id -> id + ":EMAIL").toArray(String[]::new));
    }

    public static UUID transaction(JdbcClient jdbc, String reference) {
        return jdbc.sql("SELECT id FROM financial_transaction WHERE transaction_reference = :ref")
                .param("ref", reference).query(UUID.class).single();
    }
}
