package com.apexbank.modules.account.application.mapping;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ChangeDefaultPhoneUpi {
    private final AccountAccess accounts;
    private final DefaultPhoneUpi upi;
    private final AuditRecorder audit;

    @Transactional
    public Destination map(AuthenticatedIdentity identity, UUID accountId) {
        var account = accounts.lockForFinancialActivity(identity, accountId);
        var mapping = upi.remap(account.customerId(), account.accountId());
        if (mapping.changed()) {
            var previous = mapping.previousAccountId() == null ? null
                    : AuditState.defaultUpiDestination(mapping.previousAccountId());
            audit.recordActorEvent(identity.userId(), identity.role(), account.branchId(), "DEFAULT_PHONE_UPI_REMAPPED",
                    "UPI", mapping.upiId().toString(), previous, AuditState.defaultUpiDestination(account.accountId()), null);
        }
        return new Destination(account.accountId(), mapping.upiAddress());
    }

    public record Destination(UUID accountId, String upiAddress) {
        @Override
        public String toString() {
            return "DefaultPhoneUpiDestination[REDACTED]";
        }
    }
}
