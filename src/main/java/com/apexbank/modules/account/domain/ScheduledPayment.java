package com.apexbank.modules.account.domain;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@DynamicUpdate
@Table(name = "scheduled_payment")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ScheduledPayment {
    private static final Duration EXECUTION_GRACE = Duration.ofMinutes(10);

    @Id
    private UUID id;
    private UUID sourceUserAccountId;
    private UUID sourceCustomerId;
    private UUID sourceAccountId;
    private UUID sourceUpiId;
    private UUID sourceUpiIdentity;
    private String sourceUpiSnapshot;
    private UUID receiverCustomerId;
    private UUID receiverAccountId;
    private UUID receiverUpiId;
    private UUID receiverUpiIdentity;
    private String receiverUpiSnapshot;
    private String receiverPhoneSnapshot;
    @Column(precision = 19, scale = 2)
    private BigDecimal amount;
    @Column(precision = 19, scale = 2)
    private BigDecimal authorizedFee;
    private String remark;
    private UUID pinRevision;
    private long authRevision;
    private boolean otpAuthorized;
    private Instant scheduledAt;
    private Instant executionDeadline;
    @Enumerated(EnumType.STRING)
    private Status status;
    private Instant createdAt;
    private Instant updatedAt;

    public static ScheduledPayment create(UUID user, Party source, Party receiver, String receiverPhone,
                                          Money amount, Money fee, String remark, UUID pinRevision,
                                          long authRevision, boolean otpAuthorized, Instant scheduledAt, Instant now) {
        var payment = new ScheduledPayment();
        payment.id = UUID.randomUUID();
        payment.sourceUserAccountId = user;
        payment.sourceCustomerId = source.customerId();
        payment.sourceAccountId = source.accountId();
        payment.sourceUpiId = source.upiId();
        payment.sourceUpiIdentity = source.upiId();
        payment.sourceUpiSnapshot = source.address();
        payment.receiverCustomerId = receiver.customerId();
        payment.receiverAccountId = receiver.accountId();
        payment.receiverUpiId = receiver.upiId();
        payment.receiverUpiIdentity = receiver.upiId();
        payment.receiverUpiSnapshot = receiver.address();
        payment.receiverPhoneSnapshot = receiverPhone;
        payment.amount = Money.positive(amount.value()).value();
        payment.authorizedFee = Money.nonnegative(fee.value()).value();
        payment.remark = remark;
        payment.pinRevision = pinRevision;
        payment.authRevision = authRevision;
        payment.otpAuthorized = otpAuthorized;
        payment.scheduledAt = scheduledAt;
        payment.executionDeadline = scheduledAt.plus(EXECUTION_GRACE);
        payment.status = Status.SCHEDULED;
        payment.createdAt = now;
        payment.updatedAt = now;
        return payment;
    }

    public void begin(Instant now) {
        if (status != Status.SCHEDULED || now.isBefore(scheduledAt)) {
            throw new IllegalStateException("Schedule cannot enter processing");
        }
        status = Status.PROCESSING;
        updatedAt = now;
    }

    public void finish(boolean success, Instant now) {
        if (status != Status.PROCESSING) {
            throw new IllegalStateException("Schedule is not processing");
        }
        status = success ? Status.SUCCESS : Status.FAILED;
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }

    public enum Status { SCHEDULED, PROCESSING, SUCCESS, FAILED }

    public record Party(UUID customerId, UUID accountId, UUID upiId, String address) {}
}
