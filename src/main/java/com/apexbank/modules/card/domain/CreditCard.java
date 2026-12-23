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
import java.util.UUID;
import java.util.function.Predicate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "credit_card")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CreditCard {
    public enum Status { ISSUED, ACTIVE, BLOCKED, EXPIRED, CLOSED }

    @Id
    private UUID id;
    @Column(nullable = false, updatable = false)
    private UUID customerId;
    @Column(nullable = false, updatable = false)
    private UUID issuanceBranchId;
    @Column(insertable = false, updatable = false)
    private UUID limitReviewBranchId;
    @Column(insertable = false, updatable = false)
    private UUID limitReviewRelocationId;
    @Getter(AccessLevel.NONE)
    @Column(nullable = false, updatable = false)
    private byte[] numberCiphertext;
    @Getter(AccessLevel.NONE)
    @Column(nullable = false, updatable = false)
    private byte[] numberFingerprint;
    @Column(nullable = false, updatable = false, length = 4)
    private String lastFour;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;
    @Column(nullable = false, updatable = false)
    private Instant expiresAt;
    @Column(nullable = false, updatable = false)
    private int cvvKeyVersion;
    private Instant activatedAt;
    @Getter(AccessLevel.NONE)
    private String pinHash;
    private UUID pinRevision;
    @Column(nullable = false)
    private UUID authorizationRevision;
    @Column(nullable = false, columnDefinition = "credit_card_money")
    private BigDecimal creditLimit;
    @Column(nullable = false, columnDefinition = "credit_card_money")
    private BigDecimal outstandingAmount;
    @Column(nullable = false, columnDefinition = "credit_card_money")
    private BigDecimal creditBalance;
    private boolean onlineEnabled;
    private boolean internationalEnabled;
    private UUID automaticPaymentAccountId;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;
    @Column(nullable = false)
    private Instant updatedAt;
    @Version
    private long version;

    public UUID reviewBranchForLimit() {
        return limitReviewBranchId == null ? issuanceBranchId : limitReviewBranchId;
    }

    public static CreditCard issue(UUID id, UUID customerId, UUID branchId, byte[] ciphertext, byte[] fingerprint,
                                   String lastFour, Money limit, Instant now, Instant expiresAt) {
        return issue(id, customerId, branchId, ciphertext, fingerprint, lastFour, limit, now, expiresAt, 1);
    }

    public static CreditCard issue(UUID id, UUID customerId, UUID branchId, byte[] ciphertext, byte[] fingerprint,
                                   String lastFour, Money limit, Instant now, Instant expiresAt, int cvvKeyVersion) {
        if (cvvKeyVersion < 1) {
            throw new IllegalArgumentException("Invalid CVV key version");
        }
        if (!expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("Card expiry must follow issuance");
        }
        var card = new CreditCard();
        card.id = id;
        card.customerId = customerId;
        card.issuanceBranchId = branchId;
        card.numberCiphertext = ciphertext.clone();
        card.numberFingerprint = fingerprint.clone();
        card.lastFour = lastFour;
        card.creditLimit = Money.positive(limit.value()).value();
        card.outstandingAmount = Money.ZERO.value();
        card.creditBalance = Money.ZERO.value();
        card.status = Status.ISSUED;
        card.authorizationRevision = UUID.randomUUID();
        card.expiresAt = expiresAt;
        card.cvvKeyVersion = cvvKeyVersion;
        card.createdAt = now;
        card.updatedAt = now;
        return card;
    }

    public Status statusAt(Instant now) {
        return status == Status.CLOSED || now.isBefore(expiresAt) ? status : Status.EXPIRED;
    }

    public boolean expire(Instant now) {
        if (status == Status.CLOSED || status == Status.EXPIRED || now.isBefore(expiresAt)) {
            return false;
        }
        status = Status.EXPIRED;
        advanceAuthorization(now);
        return true;
    }

    public void activate(Instant now) {
        if (statusAt(now) != Status.ISSUED) {
            throw new IllegalStateException("Only an unexpired issued card can be activated");
        }
        status = Status.ACTIVE;
        activatedAt = now;
        advanceAuthorization(now);
    }

    public void setPin(String hash, Instant now) {
        requireStatus(Status.ACTIVE, now);
        if (hash == null || !hash.startsWith("$argon2id$")) {
            throw new IllegalArgumentException("Invalid PIN hash");
        }
        pinHash = hash;
        pinRevision = UUID.randomUUID();
        advanceAuthorization(now);
    }

    public boolean verifyPin(Predicate<String> verifier) {
        return pinHash != null && verifier.test(pinHash);
    }

    public void setBlocked(boolean blocked, Instant now) {
        requireStatus(blocked ? Status.ACTIVE : Status.BLOCKED, now);
        status = blocked ? Status.BLOCKED : Status.ACTIVE;
        advanceAuthorization(now);
    }

    public void controls(Boolean online, Boolean international, Instant now) {
        requireStatus(Status.ACTIVE, now);
        if (online != null) {
            onlineEnabled = online;
        }
        if (international != null) {
            internationalEnabled = international;
        }
        advanceAuthorization(now);
    }

    public void changeLimit(Money limit, Instant now) {
        requireStatus(Status.ACTIVE, now);
        if (limit.value().compareTo(outstandingAmount) < 0) {
            throw new IllegalArgumentException("Credit limit cannot be lower than outstanding debt");
        }
        creditLimit = Money.positive(limit.value()).value();
        advanceAuthorization(now);
    }

    public Money creditAppliedTo(Money total) {
        return new Money(creditBalance.min(total.value()));
    }

    public void postPurchase(Money total, Money applied, Instant now) {
        requireStatus(Status.ACTIVE, now);
        if (pinRevision == null || availableCredit().compareTo(total.value()) < 0
                || !creditAppliedTo(total).equals(applied)) {
            throw new IllegalArgumentException("Invalid credit card purchase amounts or credentials");
        }
        creditBalance = new Money(creditBalance.subtract(applied.value())).value();
        outstandingAmount = new Money(outstandingAmount.add(total.value()).subtract(applied.value())).value();
        updatedAt = now;
    }

    public void applyRepayment(Money amount, Instant now) {
        requireOpenForSettlement();
        outstandingAmount = Money.nonnegative(outstandingAmount.subtract(Money.positive(amount.value()).value())).value();
        updatedAt = now;
    }

    public void applyAssessment(Money amount, Instant now) {
        requireOpenForSettlement();
        outstandingAmount = Money.nonnegative(outstandingAmount.add(amount.value())).value();
        updatedAt = now;
    }

    public void applyReward(Money amount, Money debtReduction, Instant now) {
        requireOpenForSettlement();
        if (debtReduction.value().compareTo(outstandingAmount.min(amount.value())) != 0) {
            throw new IllegalArgumentException("Reward redemption must reduce debt before creating card credit");
        }
        outstandingAmount = Money.nonnegative(outstandingAmount.subtract(debtReduction.value())).value();
        creditBalance = Money.nonnegative(creditBalance.add(amount.value()).subtract(debtReduction.value())).value();
        updatedAt = now;
    }

    public void settleCreditBalance(Money amount, Instant now) {
        requireOpenForSettlement();
        if (outstandingAmount.signum() != 0 || creditBalance.compareTo(Money.positive(amount.value()).value()) != 0) {
            throw new IllegalStateException("Settlement requires the entire positive credit balance and no debt");
        }
        creditBalance = Money.ZERO.value();
        advanceAuthorization(now);
    }

    public void setAutomaticPaymentAccount(UUID source, Instant now) {
        requireOpenForSettlement();
        automaticPaymentAccountId = source;
        advanceAuthorization(now);
    }

    public void close(Instant now) {
        if (outstandingAmount.signum() != 0 || creditBalance.signum() != 0) {
            throw new IllegalStateException("Credit card balances must be settled before closure");
        }
        status = Status.CLOSED;
        automaticPaymentAccountId = null;
        advanceAuthorization(now);
    }

    private void requireOpenForSettlement() {
        if (status == Status.CLOSED) {
            throw new IllegalStateException("Closed credit cards cannot change financial state");
        }
    }

    private void requireStatus(Status required, Instant now) {
        if (statusAt(now) != required) {
            throw new IllegalStateException("Credit card is not in the required state");
        }
    }

    private void advanceAuthorization(Instant now) {
        authorizationRevision = UUID.randomUUID();
        updatedAt = now;
    }

    public BigDecimal availableCredit() {
        return creditLimit.subtract(outstandingAmount).max(BigDecimal.ZERO).add(creditBalance);
    }
}
