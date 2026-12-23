package com.apexbank.modules.account.domain;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.generator.EventType;

@Entity
@Table(name = "account")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Account {
    public enum Status { ACTIVE, SUSPENDED, CLOSURE_COOLING, CLOSED }

    public static final Duration MAX_SUSPENSION = Duration.ofDays(90);

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(updatable = false)
    private UUID id;

    @Generated(event = EventType.INSERT)
    @Column(nullable = false, unique = true, length = 12, insertable = false, updatable = false)
    private String accountNumber;

    @Column(nullable = false, updatable = false)
    private UUID customerId;

    @Column(nullable = false)
    private UUID branchId;

    @Column(insertable = false, updatable = false)
    private long branchRoutingRevision;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 16)
    private AccountType accountType;

    @Getter(AccessLevel.NONE)
    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal balance;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    private Instant suspendedUntil;

    private Instant closureCoolingEndsAt;

    private Instant closedAt;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    public static Account open(UUID customerId, UUID branchId, AccountType type, Instant now) {
        Account account = new Account();
        account.customerId = Objects.requireNonNull(customerId, "Customer is required");
        account.branchId = Objects.requireNonNull(branchId, "Branch is required");
        account.accountType = Objects.requireNonNull(type, "Account type is required");
        account.balance = Money.ZERO.value();
        account.status = Status.ACTIVE;
        account.createdAt = Objects.requireNonNull(now, "Opening time is required");
        account.updatedAt = now;
        return account;
    }

    public void relocateTo(UUID destination) {
        if (status == Status.CLOSED || branchId.equals(Objects.requireNonNull(destination))) {
            throw new IllegalStateException("A live account and a different destination branch are required");
        }
        branchId = destination;
    }

    public void applyOpeningCredit(Money amount) {
        if (status != Status.ACTIVE || balance.signum() != 0 || !createdAt.equals(updatedAt)) {
            throw new IllegalStateException("Opening credit requires a newly opened account");
        }
        balance = Money.positive(amount.value()).value();
    }

    public void suspend(Duration duration, Instant now) {
        if (status != Status.ACTIVE || duration.isZero() || duration.isNegative()
                || duration.compareTo(MAX_SUSPENSION) > 0) {
            throw new IllegalArgumentException("Invalid account suspension");
        }
        status = Status.SUSPENDED;
        suspendedUntil = now.plus(duration);
        advanceLifecycleTime(now);
    }

    public void reactivate(Instant now) {
        Instant deadline = lifecycleDeadline();
        if (deadline == null || !now.isBefore(deadline)) {
            throw new IllegalStateException("The account cannot be reactivated");
        }
        activate(now);
    }

    public void beginClosureCooling(Instant now, Instant deadline) {
        if (status != Status.ACTIVE || balance.signum() != 0 || !now.isBefore(deadline)) {
            throw new IllegalStateException("Closure cooling requires an active account with zero balance");
        }
        status = Status.CLOSURE_COOLING;
        closureCoolingEndsAt = deadline;
        advanceLifecycleTime(now);
    }

    public boolean eligibleForTransferAt(Instant now) {
        return status == Status.ACTIVE || status == Status.SUSPENDED && !now.isBefore(suspendedUntil);
    }

    public Instant lifecycleDeadline() {
        return switch (status) {
            case SUSPENDED -> suspendedUntil;
            case CLOSURE_COOLING -> closureCoolingEndsAt;
            default -> null;
        };
    }

    public boolean expireLifecycle(Instant now) {
        Instant deadline = lifecycleDeadline();
        if (deadline == null || now.isBefore(deadline)) {
            return false;
        }
        if (status == Status.SUSPENDED) {
            activate(now);
        } else {
            if (balance.signum() != 0) {
                throw new IllegalStateException("Final closure requires zero balance");
            }
            status = Status.CLOSED;
            closureCoolingEndsAt = null;
            advanceLifecycleTime(now);
            closedAt = updatedAt;
        }
        return true;
    }

    private void activate(Instant now) {
        status = Status.ACTIVE;
        suspendedUntil = null;
        closureCoolingEndsAt = null;
        advanceLifecycleTime(now);
    }

    private void advanceLifecycleTime(Instant now) {
        updatedAt = now.isAfter(updatedAt) ? now : updatedAt.plusNanos(1_000);
    }

    public void applyTransferDelta(Money delta, Instant now) {
        if (status != Status.ACTIVE || delta.value().signum() == 0) {
            throw new IllegalStateException("A transfer requires an active account and nonzero effect");
        }
        applyBalanceDelta(delta, now);
    }

    public void debitCardPurchase(Money amount, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("A card purchase requires an active account");
        }
        applyBalanceDelta(Money.ZERO.subtract(Money.positive(amount.value())), now);
    }

    public void debitCreditCardPayment(Money amount, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("A credit card payment requires an active account");
        }
        applyBalanceDelta(Money.ZERO.subtract(Money.positive(amount.value())), now);
    }

    public void creditLoanProceeds(Money amount, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("Loan disbursement requires an active account");
        }
        applyBalanceDelta(Money.positive(amount.value()), now);
    }

    public void debitLoanPayment(Money amount, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("Loan repayment requires an active account");
        }
        applyBalanceDelta(Money.ZERO.subtract(Money.positive(amount.value())), now);
    }

    public void creditCardBalanceSettlement(Money amount, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("A card credit settlement requires an active account");
        }
        applyBalanceDelta(Money.positive(amount.value()), now);
    }

    private void applyBalanceDelta(Money delta, Instant now) {
        balance = Money.nonnegative(balance().add(delta).value()).value();
        advanceLifecycleTime(now);
    }

    public Money balance() {
        return Money.nonnegative(balance);
    }
}
