package com.apexbank.modules.adminaudit.application;

import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditEntries;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadAuditLogs {
    private final CurrentIdentityService identities;
    private final AuditEntries entries;

    public Page search(AuthenticatedIdentity actor, AuditFilters filters, int page, int pageSize) {
        identities.requireEligibleAdmin(actor);
        if (page < 0 || page > 1000 || pageSize < 1 || pageSize > 100) {
            throw AuditFilters.invalid();
        }

        long total = entries.count(filters);
        long offset = (long) page * pageSize;
        var items = offset >= total ? List.<AuditEvent>of() : entries.page(filters, pageSize, offset);
        long pages = total == 0 ? 0 : (total - 1) / pageSize + 1;
        return new Page(items, page, pageSize, total, pages);
    }

    public AuditEvent.Detail detail(AuthenticatedIdentity actor, UUID id) {
        identities.requireEligibleAdmin(actor);
        return entries.detail(id).orElseThrow(() ->
                new ApexBankException("AUDIT_LOG_NOT_FOUND", HttpStatus.NOT_FOUND, "Audit record not found."));
    }

    public record Page(List<AuditEvent> items, int page, int pageSize, long totalElements, long totalPages) {}
}
