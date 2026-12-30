package com.apexbank.modules.customer.application.photo;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class ProfilePhotoCleanupListener {
    private final ProfilePhotoCleanup worker;

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.PROFILE_PHOTO_CLEANUP || !event.canStart()) {
            return;
        }
        worker.removeInactiveBatch(event::canStart);
    }
}
