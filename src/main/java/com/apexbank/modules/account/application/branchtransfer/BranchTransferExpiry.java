package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.modules.account.infrastructure.persistence.BranchTransferReadStore;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BranchTransferExpiry {
    private final BranchTransferReadStore requests;
    private final AuditRecorder audit;
    private final Clock clock;

    public Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** The caller holds the account lock. Scheduled transfers retain their open slot. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireNoOpenTransfer(UUID account, Instant now) {
        requests.removeExpiredForAccount(account, now).forEach(this::auditExpiry);
        if (requests.hasOpen(account)) {
            throw new ApexBankException("ACTIVE_BRANCH_TRANSFER_EXISTS", HttpStatus.CONFLICT,
                    "An open branch transfer request already exists for this account.");
        }
    }

    @Transactional
    public int removeExpiredBatch() {
        return auditRemoved(requests.removeExpiredBatch(now()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int removeExpiredBatch(Instant cutoff, int batchSize) {
        return auditRemoved(requests.removeExpiredBatch(cutoff, batchSize));
    }

    private int auditRemoved(List<UUID> removed) {
        removed.forEach(this::auditExpiry);
        return removed.size();
    }

    private void auditExpiry(UUID id) {
        audit.recordSystemEvent("BRANCH_TRANSFER_REQUEST_EXPIRED", "BRANCH_TRANSFER_REQUEST", id.toString());
    }
}
