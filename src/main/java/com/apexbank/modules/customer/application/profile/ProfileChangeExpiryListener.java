package com.apexbank.modules.customer.application.profile;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class ProfileChangeExpiryListener {
    private final ProfileChangeExpiry worker;

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.PROFILE_CHANGE_EXPIRY || !event.canStart()) {
            return;
        }
        worker.removeExpiredBatch();
    }
}
