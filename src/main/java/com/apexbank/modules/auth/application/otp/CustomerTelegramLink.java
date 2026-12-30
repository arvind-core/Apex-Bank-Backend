package com.apexbank.modules.auth.application.otp;

import com.apexbank.shared.scheduling.ProviderCondition;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Challenge;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Linkage;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.telegram.TelegramBot;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(ProviderCondition.class)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.telegram.http-enabled"}, havingValue = "true")
public class CustomerTelegramLink {
    private static final Duration LIFE = Duration.ofMinutes(30);
    private static final String PREFIX = "apexbank:telegram:link:";
    private final TelegramOtp otp;
    private final TelegramLinkStore store;
    private final TelegramPolling polling;
    private final ObjectProvider<TelegramBot> bots;
    private final RedisStringStore redis;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;

    CustomerTelegramLink(TelegramOtp otp, TelegramLinkStore store, TelegramPolling polling,
            ObjectProvider<TelegramBot> bots, RedisStringStore redis, AuditRecorder audit,
            PlatformTransactionManager transactions) {
        this.otp = otp;
        this.store = store;
        this.polling = polling;
        this.bots = bots;
        this.redis = redis;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setTimeout(4);
    }

    public Factor start(AuthenticatedIdentity actor, boolean unlink, String ip) {
        try {
            var issued = otp.start(actor, unlink ? OtpPurpose.TELEGRAM_UNLINK : OtpPurpose.TELEGRAM_LINK,
                    OtpRequestContext.fromTrustedIp(ip));
            return new Factor("SECOND_FACTOR_REQUIRED", issued.challengeReference(), issued.expiresAt(), issued.timing());
        } catch (DataAccessException | TransactionException unavailable) {
            throw EmailChangeAccountAccess.authenticationUnavailable();
        }
    }

    public PendingLink begin(AuthenticatedIdentity actor, UUID proof, String ip) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        var context = OtpRequestContext.fromTrustedIp(ip);
        otp.admitCompletion(actor.userId(), proof, context);
        try {
            String username = requireBot().username();
            var hint = transaction.execute(status -> {
                var owner = otp.lock(actor);
                requireAction(OtpPurpose.TELEGRAM_LINK, store.lockCustomer(owner.customerId()));
                return store.active(owner.customerId()).orElse(null);
            });
            String cached = hint == null ? null : rawToken(hint);
            UUID candidate = UUID.randomUUID();
            String token = TelegramLinkTokens.generate();
            // An immutable cache slot exists before its durable row can become visible. Orphaned slots expire.
            redis.set(rawKey(candidate), token, LIFE);
            var result = transaction.execute(status -> beginLocked(actor, proof, hint, cached, candidate, token));
            String raw = result.id().equals(candidate) ? token : rawToken(result);
            if (raw == null) {
                if (result.chat() != null) {
                    throw error("TELEGRAM_LINK_ALREADY_MATCHED", HttpStatus.CONFLICT,
                            "A Telegram start was matched. Verify the existing request.");
                }
                throw unavailable();
            }
            cacheActive(result, raw, actor.userId());
            return new PendingLink("PENDING", "https://t.me/" + username + "?start=" + raw, result.expiresAt());
        } catch (DataAccessException | TransactionException unavailable) {
            throw unavailable();
        } catch (TelegramBot.Unavailable unavailable) {
            throw unavailable();
        }
    }

    private Challenge beginLocked(AuthenticatedIdentity actor, UUID proof, Challenge hint, String cached,
            UUID candidate, String token) {
        var owner = otp.lock(actor);
        var linkage = store.lockCustomer(owner.customerId());
        requireAction(OtpPurpose.TELEGRAM_LINK, linkage);
        var active = store.active(owner.customerId()).orElse(null);
        boolean current = current(owner, linkage, active);
        boolean replay = current && active.proof().equals(proof);
        if (!replay) {
            otp.consume(owner, linkage, OtpPurpose.TELEGRAM_LINK, proof);
        }
        if (current && (active.chat() != null || hint == null || !active.id().equals(hint.id()) || cached != null)) {
            if (!replay) {
                store.replaceProof(active.id(), proof);
            }
            return active;
        }
        if (active != null) {
            store.expire(owner.customerId());
        }
        String hash = TelegramLinkTokens.hash(token);
        Instant expiry = store.create(candidate, owner.customerId(), proof, owner.account().getAuthRevision(),
                linkage.revision(), hash, replay ? active.expiresAt() : null);
        return new Challenge(candidate, proof, owner.account().getAuthRevision(), linkage.revision(), hash, null, expiry, false);
    }

    public void unlink(AuthenticatedIdentity actor, UUID proof, String ip) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        otp.admitCompletion(actor.userId(), proof, OtpRequestContext.fromTrustedIp(ip));
        try {
            transaction.executeWithoutResult(status -> {
                var owner = otp.lock(actor);
                var linkage = store.lockCustomer(owner.customerId());
                otp.consume(owner, linkage, OtpPurpose.TELEGRAM_UNLINK, proof);
                store.expire(owner.customerId());
                UUID revision = store.setChat(owner.customerId(), null);
                if (linkage.linked()) {
                    notice(owner, NotificationType.TELEGRAM_UNLINKED, revision);
                }
            });
        } catch (DataAccessException | TransactionException unavailable) {
            throw EmailChangeAccountAccess.authenticationUnavailable();
        }
    }

    public boolean verify(AuthenticatedIdentity actor, String ip) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        try {
            var state = transaction.execute(status -> finish(actor));
            if (state == Verification.LINKED || state == Verification.CONTENDED) {
                return state == Verification.LINKED;
            }
            otp.admitCompletion(actor.userId(), actor.userId(), OtpRequestContext.fromTrustedIp(ip));
            try {
                polling.poll(requireBot());
            } catch (TelegramBot.Unavailable interrupted) {
                if (transaction.execute(status -> finish(actor)) == Verification.LINKED) {
                    return true;
                }
                throw interrupted;
            }
            return transaction.execute(status -> finish(actor)) == Verification.LINKED;
        } catch (TelegramBot.Unavailable | DataAccessException | TransactionException failure) {
            throw unavailable();
        }
    }

    private Verification finish(AuthenticatedIdentity actor) {
        var owner = otp.lock(actor);
        var linkage = store.lockCustomer(owner.customerId());
        requireAction(OtpPurpose.TELEGRAM_LINK, linkage);
        var challenge = store.active(owner.customerId()).orElse(null);
        if (challenge == null && !store.hasExpired(owner.customerId())
                || challenge != null && (challenge.authRevision() != owner.account().getAuthRevision()
                    || !linkage.revision().equals(challenge.linkageRevision()))) {
            throw error("TELEGRAM_LINK_NOT_FOUND", HttpStatus.NOT_FOUND, "No active Telegram link request was found.");
        }
        if (challenge == null || challenge.expired()) {
            throw error("TELEGRAM_LINK_EXPIRED", HttpStatus.GONE, "The Telegram link request has expired.");
        }
        if (challenge.chat() == null) {
            return Verification.PENDING;
        }
        if (!store.claimChat(challenge.chat())) {
            return Verification.CONTENDED;
        }
        if (store.chatIsLinked(challenge.chat())) {
            throw chatAlreadyLinked();
        }
        if (!store.consume(challenge.id())) {
            throw error("TELEGRAM_LINK_EXPIRED", HttpStatus.GONE, "The Telegram link request has expired.");
        }
        UUID revision;
        try {
            revision = store.setChat(owner.customerId(), challenge.chat());
        } catch (DuplicateKeyException collision) {
            throw chatAlreadyLinked();
        }
        notice(owner, NotificationType.TELEGRAM_LINKED, revision);
        return Verification.LINKED;
    }

    private void notice(EmailChangeAccountAccess.Owner owner, NotificationType type, UUID revision) {
        audit.recordActorOutcome(owner.id(), "CUSTOMER", null, type.name(), "CUSTOMER", owner.customerId().toString(),
                AuditCommunication.user(type, owner.id(), revision));
    }

    static void requireAction(OtpPurpose purpose, Linkage linkage) {
        if (purpose == OtpPurpose.TELEGRAM_LINK && linkage.linked()) {
            throw error("TELEGRAM_ACCOUNT_ALREADY_LINKED", HttpStatus.CONFLICT, "Unlink Telegram before linking another chat.");
        }
    }

    private static boolean current(EmailChangeAccountAccess.Owner owner, Linkage linkage, Challenge challenge) {
        return challenge != null && !challenge.expired() && challenge.authRevision() == owner.account().getAuthRevision()
                && linkage.revision().equals(challenge.linkageRevision());
    }

    private String rawToken(Challenge challenge) {
        return redis.get(rawKey(challenge.id())).filter(TelegramLinkTokens::valid)
                .filter(token -> TelegramLinkTokens.hash(token).equals(challenge.hash())).orElse(null);
    }

    private void cacheActive(Challenge result, String raw, UUID user) {
        Duration remaining = Duration.between(Instant.now(), result.expiresAt());
        if (remaining.toMillis() < 1) {
            return;
        }
        try {
            redis.set(rawKey(result.id()), raw, remaining);
            redis.set(PREFIX + "token:" + result.hash(), user.toString(), remaining);
            redis.set(PREFIX + "active:" + user, result.id().toString(), remaining);
        } catch (DataAccessException unavailable) {
            // The durable challenge remains authoritative, and the raw slot was staged before commit.
        }
    }

    private static String rawKey(UUID id) {
        return PREFIX + "raw:" + id;
    }

    private TelegramBot requireBot() {
        var bot = bots.getIfAvailable();
        if (bot == null) {
            throw unavailable();
        }
        return bot;
    }

    private static ApexBankException chatAlreadyLinked() {
        return error("TELEGRAM_CHAT_ALREADY_LINKED", HttpStatus.CONFLICT, "This Telegram chat is already linked.");
    }

    private static ApexBankException unavailable() {
        return error("TELEGRAM_POLL_TEMPORARILY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Telegram linkage is temporarily unavailable.");
    }

    private static ApexBankException error(String code, HttpStatus status, String message) {
        return new ApexBankException(code, status, message);
    }

    private enum Verification { PENDING, CONTENDED, LINKED }
    public record Factor(String status, UUID challengeId, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {}
    public record PendingLink(String status, String botLink, Instant expiresAt) {
        @Override public String toString() { return "PendingTelegramLink[REDACTED]"; }
    }
}
