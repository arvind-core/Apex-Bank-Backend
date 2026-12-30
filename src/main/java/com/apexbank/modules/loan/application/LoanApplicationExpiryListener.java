package com.apexbank.modules.loan.application;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class LoanApplicationExpiryListener {
    private final LoanApplicationExpiry worker;

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.LOAN_APPLICATION_EXPIRY || !event.canStart()) {
            return;
        }
        worker.removeExpiredBatch();
    }
}
