package com.apexbank.modules.card.application;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.application.DebitCardAccess.LockedCard;
import com.apexbank.modules.card.domain.DebitCard.Status;
import com.apexbank.modules.card.infrastructure.persistence.DebitCardRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction.REPLACE_CARD;

@Service
public class DebitCardReplacement {
    private static final String OPERATION = "DEBIT_CARD_REPLACEMENT";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final DebitCardAccess access;
    private final DebitCardRepository cards;
    private final DebitCards issuance;
    private final DebitCardLifecycle lifecycle;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final JsonMapper json;
    private final TransactionTemplate transaction;

    DebitCardReplacement(DebitCardAccess access, DebitCardRepository cards, DebitCards issuance, DebitCardLifecycle lifecycle,
                         BankConfigurationService configuration, IdempotencyService idempotency,
                         ObjectProvider<CustomerAccountOtp> otp, JsonMapper json, PlatformTransactionManager transactions) {
        this.access = access;
        this.cards = cards;
        this.issuance = issuance;
        this.lifecycle = lifecycle;
        this.configuration = configuration;
        this.idempotency = idempotency;
        this.otp = otp;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Result submit(AuthenticatedIdentity actor, UUID cardId, UUID proof, String key, String ip) {
        String keyDigest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(OPERATION).uuid("cardId", cardId).build();
        var binding = RequestFingerprint.builder("DebitCardReplacementProof")
                .uuid("cardId", cardId).text("submission", keyDigest).build();
        var scope = Scope.authenticated(actor.userId(), OPERATION);
        Attempt result = transaction.execute(tx -> {
            var locked = access.lock(actor, cardId);
            if (proof == null) {
                var replay = idempotency.replaySnapshot(scope, key, fingerprint);
                if (replay.isPresent()) {
                    return replaced(replay.get());
                }
                validate(locked, configuration.getDebitCardPolicy());
                return new AwaitingVerification(generation(locked));
            }
            return replaced(idempotency.executeWithSnapshot(scope, key,
                    fingerprint, RETENTION, () -> {
                        var policy = configuration.getDebitCardPolicy();
                        validate(locked, policy);
                        verification().consumeCardAction(actor, cardId, REPLACE_CARD, binding, generation(locked), proof);
                        var now = access.now();
                        var old = locked.card();
                        var previousStatus = old.getStatus();
                        old.recordReplacement(now);
                        lifecycle.record(actor, locked.account().branchId(), old, previousStatus,
                                "DEBIT_CARD_REPLACED", null, now);
                        var issuedAt = now.isAfter(old.getCreatedAt()) ? now : old.getCreatedAt().plus(1, ChronoUnit.MICROS);
                        var replacement = issuance.createCard(old.getAccountId(), policy, issuedAt, old);
                        access.audit(actor, replacement, "DEBIT_CARD_REPLACEMENT_ISSUED");
                        return new Snapshot(replacement.getId(), json.writeValueAsString(DebitCardView.of(replacement, issuedAt)));
                    }));
        });
        return switch (result) {
            case Replaced replaced -> replaced;
            case AwaitingVerification pending -> new VerificationRequired(verification().startCardAction(actor, cardId,
                    REPLACE_CARD, binding, ip, () -> {
                        var current = currentGeneration(actor, cardId);
                        if (!current.equals(pending.generation())) {
                            throw notEligible();
                        }
                        return current;
                    }));
        };
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, UUID reference, String code, String ip) {
        return verification().verifyCardAction(actor, cardId, REPLACE_CARD, reference, code, ip,
                () -> currentGeneration(actor, cardId));
    }

    private String currentGeneration(AuthenticatedIdentity actor, UUID cardId) {
        var locked = access.lock(actor, cardId);
        validate(locked, configuration.getDebitCardPolicy());
        return generation(locked);
    }

    private void validate(LockedCard locked, DebitCardPolicy policy) {
        DebitCardAccess.requireEligible(locked.account(), policy);
        var old = locked.card();
        var status = old.statusAt(access.now());
        if (status == Status.ISSUED || status == Status.CLOSED || status == Status.REPLACED
                || cards.findFirstByAccountIdOrderByCreatedAtDescIdDesc(old.getAccountId())
                        .filter(latest -> latest.getId().equals(old.getId())).isEmpty()) {
            throw notEligible();
        }
    }

    private static String generation(LockedCard locked) {
        return REPLACE_CARD.name() + ":" + locked.card().getAccountId() + ":" + locked.card().stateRevision();
    }

    private CustomerAccountOtp verification() {
        var service = otp.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return service;
    }

    private Replaced replaced(Snapshot snapshot) {
        return new Replaced(json.readValue(snapshot.payload(), DebitCardView.class));
    }

    private static ApexBankException notEligible() {
        return new ApexBankException("CARD_REPLACEMENT_NOT_ELIGIBLE", HttpStatus.CONFLICT,
                "The debit card is not eligible for replacement.");
    }

    public sealed interface Result permits Replaced, VerificationRequired {}
    public record Replaced(DebitCardView card) implements Result, Attempt {}
    public record VerificationRequired(Challenge challenge) implements Result {}
    private sealed interface Attempt permits Replaced, AwaitingVerification {}
    private record AwaitingVerification(String generation) implements Attempt {}
}
