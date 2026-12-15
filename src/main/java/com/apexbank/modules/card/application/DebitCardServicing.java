package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.application.DebitCardAccess.LockedCard;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.domain.DebitCard.PermanentBlockReason;
import com.apexbank.modules.card.domain.DebitCard.Status;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DebitCardServicing {
    private final DebitCardAccess access;
    private final BankConfigurationService configuration;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final DebitCardLifecycle lifecycle;
    private final TransactionTemplate transaction;

    DebitCardServicing(DebitCardAccess access, BankConfigurationService configuration,
                      ObjectProvider<CustomerAccountOtp> otp, DebitCardLifecycle lifecycle,
                      PlatformTransactionManager transactions) {
        this.access = access;
        this.configuration = configuration;
        this.otp = otp;
        this.lifecycle = lifecycle;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Result block(AuthenticatedIdentity actor, UUID cardId, BlockReason reason, UUID proof, String ip) {
        return submit(actor, cardId, new Block(Objects.requireNonNull(reason)), proof, ip);
    }

    public Result unblock(AuthenticatedIdentity actor, UUID cardId, UUID proof, String ip) {
        return submit(actor, cardId, new Unblock(), proof, ip);
    }

    public Result updateControls(AuthenticatedIdentity actor, UUID cardId, Boolean online, Boolean international,
                                 UUID proof, String ip) {
        if (online == null && international == null) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Provide at least one usage control.");
        }
        return submit(actor, cardId, new Controls(online, international), proof, ip);
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, Operation operation,
                            UUID challengeId, String code, String ip) {
        return verificationService().verifyCardAction(actor, cardId, operation.action, challengeId, code, ip,
                () -> currentGeneration(actor, cardId, operation));
    }

    private Result submit(AuthenticatedIdentity actor, UUID cardId, Change change, UUID proof, String ip) {
        Operation operation = change.operation();
        Attempt attempt = transaction.execute(tx -> {
            var locked = access.lock(actor, cardId);
            var card = locked.card();
            var now = access.now();
            var status = card.statusAt(now);
            if (change instanceof Block block && block.reason().permanent() != null
                    && status == Status.PERMANENTLY_UNUSABLE && card.getPermanentBlockReason() == block.reason().permanent()) {
                return new Applied(DebitCardView.of(card, now));
            }
            validate(operation, locked, status);
            if (change.alreadyApplied(card)) {
                return new Applied(DebitCardView.of(card, now));
            }

            if (proof == null && change.requiresOtp(card)) {
                return new AwaitingProof(generation(locked, operation));
            }
            if (proof != null) {
                verificationService().consumeCardAction(actor, cardId, operation.action, fingerprint(cardId, change),
                        generation(locked, operation), proof);
            }
            now = access.now();
            DebitCardAccess.requireNonterminal(card.statusAt(now));
            apply(actor, locked, change, now);
            return new Applied(DebitCardView.of(card, now));
        });
        return switch (attempt) {
            case Applied completed -> completed;
            case AwaitingProof pending -> new VerificationRequired(verificationService().startCardAction(
                    actor, cardId, operation.action, fingerprint(cardId, change), ip, () -> {
                        String current = currentGeneration(actor, cardId, operation);
                        if (!pending.generation().equals(current)) {
                            throw changed();
                        }
                        return current;
                    }));
        };
    }

    private void validate(Operation operation, LockedCard locked, Status status) {
        DebitCardAccess.requireNonterminal(status);
        if (operation == Operation.UNBLOCK && status != Status.BLOCKED) {
            throw new ApexBankException("CARD_NOT_BLOCKED", HttpStatus.CONFLICT, "The debit card is not blocked.");
        }
        if (operation == Operation.CONTROLS) {
            DebitCardAccess.requireUsable(status);
        }
        if (status == Status.ISSUED) {
            throw new ApexBankException("CARD_NOT_ACTIVE", HttpStatus.CONFLICT, "Activate the debit card first.");
        }
        if (operation != Operation.BLOCK) {
            DebitCardAccess.requireEligible(locked.account(), configuration.getDebitCardPolicy());
        }
    }

    private String currentGeneration(AuthenticatedIdentity actor, UUID cardId, Operation operation) {
        var locked = access.lock(actor, cardId);
        var status = locked.card().statusAt(access.now());
        validate(operation, locked, status);
        return generation(locked, operation);
    }

    private void apply(AuthenticatedIdentity actor, LockedCard locked, Change change, Instant now) {
        var card = locked.card();
        switch (change) {
            case Block block -> {
                if (block.reason().permanent() == null) {
                    card.block(now);
                    access.auditChange(actor, card, "DEBIT_CARD_BLOCKED", AuditState.status(Status.ACTIVE.name()),
                            AuditState.status(Status.BLOCKED.name()), block.reason().name());
                } else {
                    var before = card.getStatus();
                    card.reportMissing(block.reason().permanent(), now);
                    lifecycle.record(actor, locked.account().branchId(), card, before, "DEBIT_CARD_REPORTED_MISSING",
                            block.reason().name(), now);
                }
            }
            case Unblock ignored -> {
                card.unblock(now);
                access.auditChange(actor, card, "DEBIT_CARD_UNBLOCKED", AuditState.status(Status.BLOCKED.name()),
                        AuditState.status(Status.ACTIVE.name()), null);
            }
            case Controls controls -> {
                var previous = usageState(card);
                if (card.updateUsageControls(controls.online(), controls.international(), now)) {
                    access.auditChange(actor, card, "DEBIT_CARD_CONTROLS_UPDATED", previous, usageState(card), null);
                }
            }
        }
    }

    private static AuditState usageState(DebitCard card) {
        return AuditState.debitCardControls(card.isOnlineEnabled(), card.isInternationalEnabled());
    }

    private static String generation(LockedCard locked, Operation operation) {
        String subject = operation == Operation.BLOCK ? locked.card().getAccountId().toString() : locked.activationGeneration();
        return operation.name() + ":" + subject + ":" + locked.card().stateRevision();
    }

    private static RequestFingerprint fingerprint(UUID cardId, Change change) {
        var request = RequestFingerprint.builder("DebitCardServicing").uuid("cardId", cardId)
                .text("operation", change.operation().name());
        return switch (change) {
            case Block block -> request.text("reason", block.reason().name()).build();
            case Unblock ignored -> request.build();
            case Controls controls -> request.text("onlineEnabled", Objects.toString(controls.online(), "omitted"))
                    .text("internationalEnabled", Objects.toString(controls.international(), "omitted")).build();
        };
    }

    private CustomerAccountOtp verificationService() {
        var verification = otp.getIfAvailable();
        if (verification == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return verification;
    }

    private static ApexBankException changed() {
        return new ApexBankException("CARD_STATE_CHANGED", HttpStatus.CONFLICT, "The debit card changed. Retry the operation.");
    }

    public enum BlockReason {
        CUSTOMER_REQUEST, SUSPECTED_FRAUD, LOST, STOLEN;

        PermanentBlockReason permanent() {
            return switch (this) {
                case LOST -> PermanentBlockReason.LOST;
                case STOLEN -> PermanentBlockReason.STOLEN;
                case CUSTOMER_REQUEST, SUSPECTED_FRAUD -> null;
            };
        }
    }

    public enum Operation {
        BLOCK(CardAction.BLOCK), UNBLOCK(CardAction.UNBLOCK), CONTROLS(CardAction.UPDATE_CONTROLS);

        private final CardAction action;

        Operation(CardAction action) {
            this.action = action;
        }
    }

    public sealed interface Result permits Applied, VerificationRequired {}
    public record Applied(DebitCardView card) implements Result, Attempt {}
    public record VerificationRequired(Challenge challenge) implements Result {}

    private sealed interface Attempt permits Applied, AwaitingProof {}
    private record AwaitingProof(String generation) implements Attempt {}

    private sealed interface Change permits Block, Unblock, Controls {
        Operation operation();

        default boolean requiresOtp(DebitCard card) {
            return true;
        }

        default boolean alreadyApplied(DebitCard card) {
            return false;
        }
    }

    private record Block(BlockReason reason) implements Change {
        @Override public Operation operation() { return Operation.BLOCK; }

        @Override public boolean alreadyApplied(DebitCard card) {
            return reason.permanent() == null && card.getStatus() == Status.BLOCKED;
        }
    }

    private record Unblock() implements Change {
        @Override public Operation operation() { return Operation.UNBLOCK; }
    }

    private record Controls(Boolean online, Boolean international) implements Change {
        @Override public Operation operation() { return Operation.CONTROLS; }

        @Override
        public boolean requiresOtp(DebitCard card) {
            return Boolean.TRUE.equals(online) && !card.isOnlineEnabled()
                    || Boolean.TRUE.equals(international) && !card.isInternationalEnabled();
        }

        @Override
        public boolean alreadyApplied(DebitCard card) {
            return (online == null || online == card.isOnlineEnabled())
                    && (international == null || international == card.isInternationalEnabled());
        }
    }
}
