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

    public static UUID transaction(JdbcClient jdbc, String reference) {
        return jdbc.sql("SELECT id FROM financial_transaction WHERE transaction_reference = :ref")
                .param("ref", reference).query(UUID.class).single();
    }
}
