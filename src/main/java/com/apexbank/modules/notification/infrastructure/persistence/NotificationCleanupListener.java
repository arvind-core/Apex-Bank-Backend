package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class NotificationCleanupListener {
    private final NotificationCleanup worker;

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.NOTIFICATION_CLEANUP || !event.canStart()) {
            return;
        }
        worker.runDueBatch();
    }
}
