package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class NotificationReconciliationListener {
    private final NotificationReconciliation worker;

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.NOTIFICATION_RECONCILIATION || !event.canStart()) {
            return;
        }
        for (NotificationReconciliation.Source source : NotificationReconciliation.Source.values()) {
            if (event.canStart()) {
                worker.runBatch(source);
            }
        }
    }
}
