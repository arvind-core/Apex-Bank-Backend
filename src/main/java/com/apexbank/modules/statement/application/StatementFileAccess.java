package com.apexbank.modules.statement.application;

import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.infrastructure.StatementCache;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NEVER)
public class StatementFileAccess {
    private final StatementFileTransactions transactions;
    private final StatementStorage storage;
    private final StatementCache cache;

    public Download download(AuthenticatedIdentity actor, UUID id) {
        var access = transactions.authorizeFile(actor, id);
        byte[] bytes = fetch(cache.resolve(access));
        var current = transactions.authorizeFile(actor, id);
        if (!current.object().equals(access.object())) {
            throw Statements.fileExpired();
        }
        cache.repair(current);
        return new Download(current.object().filename(), current.object().mediaType(), bytes);
    }

    public ResendAccepted resend(AuthenticatedIdentity actor, UUID id, String key) {
        if (key != null) {
            var prior = transactions.replayResend(actor, id, key);
            if (prior.isPresent()) {
                return new ResendAccepted(id, prior.orElseThrow());
            }
        }
        var access = transactions.authorizeFile(actor, id);
        fetch(cache.resolve(access));
        UUID delivery = transactions.acceptResend(actor, id, key, access.object());
        cache.repair(access);
        return new ResendAccepted(id, delivery);
    }

    private byte[] fetch(StatementObject object) {
        try {
            return storage.get(object).orElseThrow(Statements::fileExpired);
        } catch (StatementStorage.Unavailable failure) {
            throw Statements.unavailable();
        }
    }

    public record Download(String filename, String mediaType, byte[] bytes) {
        @Override public String toString() { return "StatementDownload[REDACTED]"; }
    }

    public record ResendAccepted(UUID statementRequestId, UUID resendRequestId) {}
}
