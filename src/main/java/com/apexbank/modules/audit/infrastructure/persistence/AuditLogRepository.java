package com.apexbank.modules.audit.infrastructure.persistence;

import com.apexbank.modules.audit.domain.AuditLog;
import java.util.UUID;
import org.springframework.data.repository.Repository;

public interface AuditLogRepository extends Repository<AuditLog, UUID> {

    AuditLog saveAndFlush(AuditLog auditLog);
}