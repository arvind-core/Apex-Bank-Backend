package com.apexbank.modules.card.domain;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "debit_card")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DebitCard {

    public enum Status {
        ISSUED, ACTIVE, BLOCKED, REPLACED, EXPIRED, CLOSED, PERMANENTLY_UNUSABLE;

        public boolean current() {
            return this == ISSUED || this == ACTIVE || this == BLOCKED;
        }
    }

    public enum PermanentBlockReason { LOST, STOLEN }

    @Id
    @Column(updatable = false)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID accountId;

    @Column(updatable = false)
    private UUID replacesCardId;

    @Getter(AccessLevel.NONE)
    @Column(nullable = false)
    private byte[] numberCiphertext;

    @Getter(AccessLevel.NONE)
    @Column(nullable = false)
    private byte[] numberFingerprint;

    @Column(nullable = false, length = 4)
    private String lastFour;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;
    @Column(nullable = false, updatable = false)
    private int cvvKeyVersion;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private Status status;

    @Enumerated(EnumType.STRING)
    private PermanentBlockReason permanentBlockReason;

    private Instant activatedAt;

    @Getter(AccessLevel.NONE)
    @Column(columnDefinition = "text")
    private String pinHash;

    private UUID pinRevision;

    @Column(nullable = false)
    private boolean onlineEnabled;

    @Column(nullable = false)
    private boolean internationalEnabled;

    @Column(nullable = false)
    private BigDecimal domesticTransactionLimit;

    @Column(nullable = false)
    private BigDecimal domesticMonthlyLimit;

    @Column(nullable = false)
    private BigDecimal internationalTransactionLimit;

    @Column(nullable = false)
    private BigDecimal internationalMonthlyLimit;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @Version
    @Getter(AccessLevel.NONE)
    private Long version;

    public static DebitCard issue(UUID id, UUID accountId, byte[] ciphertext, byte[] fingerprint,
                                 String lastFour, Instant expiresAt, Limits limits, Instant now) {
        return issue(id, accountId, ciphertext, fingerprint, lastFour, expiresAt, limits, now, 1);
    }

    public static DebitCard issue(UUID id, UUID accountId, byte[] ciphertext, byte[] fingerprint,
                                 String lastFour, Instant expiresAt, Limits limits, Instant now, int cvvKeyVersion) {
        if (cvvKeyVersion < 1) {
            throw new IllegalArgumentException("Invalid CVV key version");
        }
        if (!expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("Debit card expiry must follow issuance");
        }
        DebitCard card = new DebitCard();
        card.id = Objects.requireNonNull(id);
        card.accountId = Objects.requireNonNull(accountId);
        card.numberCiphertext = ciphertext.clone();
        card.numberFingerprint = fingerprint.clone();
        card.lastFour = Objects.requireNonNull(lastFour);
        card.expiresAt = expiresAt;
        card.cvvKeyVersion = cvvKeyVersion;
        card.status = Status.ISSUED;
        card.domesticTransactionLimit = limits.domesticTransaction().value();
        card.domesticMonthlyLimit = limits.domesticMonthly().value();
        card.internationalTransactionLimit = limits.internationalTransaction().value();
        card.internationalMonthlyLimit = limits.internationalMonthly().value();
        card.createdAt = now;
        card.updatedAt = now;
        return card;
    }

    public Status statusAt(Instant now) {
        return status.current() && !now.isBefore(expiresAt) ? Status.EXPIRED : status;
    }

    public static DebitCard replace(DebitCard old, UUID id, byte[] ciphertext, byte[] fingerprint,
                                    String lastFour, Instant expiresAt, Limits limits, Instant now) {
        return replace(old, id, ciphertext, fingerprint, lastFour, expiresAt, limits, now, 1);
    }

    public static DebitCard replace(DebitCard old, UUID id, byte[] ciphertext, byte[] fingerprint,
                                    String lastFour, Instant expiresAt, Limits limits, Instant now, int cvvKeyVersion) {
        var replacement = issue(id, old.accountId, ciphertext, fingerprint, lastFour, expiresAt, limits, now, cvvKeyVersion);
        replacement.replacesCardId = old.id;
        return replacement;
    }

    public void recordReplacement(Instant now) {
        if (status.current()) {
            finish(statusAt(now) == Status.EXPIRED ? Status.EXPIRED : Status.REPLACED, now);
        }
    }

    public void recordAccountClosure(Instant now) {
        if (status.current()) {
            finish(statusAt(now) == Status.EXPIRED ? Status.EXPIRED : Status.CLOSED, now);
        }
    }

    public void reportMissing(PermanentBlockReason reason, Instant now) {
        Status current = statusAt(now);
        if (current != Status.ACTIVE && current != Status.BLOCKED) {
            throw new IllegalStateException("Only an active or blocked card may be reported missing");
        }
        permanentBlockReason = Objects.requireNonNull(reason);
        finish(Status.PERMANENTLY_UNUSABLE, now);
    }

    private void finish(Status terminal, Instant now) {
        status = terminal;
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }

    public Limits limits() {
        return new Limits(new Money(domesticTransactionLimit), new Money(domesticMonthlyLimit),
                new Money(internationalTransactionLimit), new Money(internationalMonthlyLimit));
    }

    public void changeLimit(Limits.Type type, Money amount, Instant now) {
        if (statusAt(now) != Status.ACTIVE) {
            throw new IllegalStateException("Only an active debit card can change limits");
        }
        limits().with(type, amount);
        switch (type) {
            case DOMESTIC_PER_TRANSACTION -> domesticTransactionLimit = amount.value();
            case DOMESTIC_MONTHLY -> domesticMonthlyLimit = amount.value();
            case INTERNATIONAL_PER_TRANSACTION -> internationalTransactionLimit = amount.value();
            case INTERNATIONAL_MONTHLY -> internationalMonthlyLimit = amount.value();
        }
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }

    public void recordElapsedExpiry(Instant now) {
        if (!status.current() || statusAt(now) != Status.EXPIRED) {
            throw new IllegalStateException("Only a current card past expiry may be marked expired");
        }
        finish(Status.EXPIRED, now);
    }

    public boolean matchesPin(Predicate<String> verifier) {
        return pinHash != null && verifier.test(pinHash);
    }

    public void setPin(String protectedPin, Instant now) {
        if (statusAt(now) != Status.ACTIVE || protectedPin == null || !protectedPin.startsWith("$argon2id$")) {
            throw new IllegalStateException("A protected PIN may only be set on an active debit card");
        }
        pinHash = protectedPin;
        pinRevision = UUID.randomUUID();
        updatedAt = now;
    }

    public void activate(Instant now) {
        if (statusAt(now) != Status.ISSUED) {
            throw new IllegalStateException("Only an unexpired issued card may be activated");
        }
        status = Status.ACTIVE;
        activatedAt = now;
        updatedAt = now;
    }

    public long stateRevision() {
        return version;
    }

    public void block(Instant now) {
        transition(Status.ACTIVE, Status.BLOCKED, now);
    }

    public void unblock(Instant now) {
        transition(Status.BLOCKED, Status.ACTIVE, now);
    }

    public boolean updateUsageControls(Boolean online, Boolean international, Instant now) {
        if (statusAt(now) != Status.ACTIVE) {
            throw new IllegalStateException("Only an unexpired active card may change its usage controls");
        }
        boolean nextOnline = online == null ? onlineEnabled : online;
        boolean nextInternational = international == null ? internationalEnabled : international;
        if (nextOnline == onlineEnabled && nextInternational == internationalEnabled) {
            return false;
        }
        onlineEnabled = nextOnline;
        internationalEnabled = nextInternational;
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
        return true;
    }

    private void transition(Status from, Status to, Instant now) {
        if (statusAt(now) != from) {
            throw new IllegalStateException("Invalid debit-card status transition");
        }
        status = to;
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }
}
