package com.apexbank.modules.finance.application.central;

import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.BankConfigurationService.TransferPolicies;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TransferFunds {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private final BankConfigurationService configuration;
    private final CentralLedgerPosting posting;
    private final JdbcClient jdbc;

    /** The caller serializes outgoing operations by customer and holds both account locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID execute(Instruction instruction, AccountBalances accountBalances, boolean authorizationRequired,
                        Authorization authorization, Consumer<Money> review, Consumer<Money> consumeReview) {
        var rules = configuration.getTransferPolicies();
        var rail = rail(instruction.method(), rules);
        if (review != null) {
            review.accept(rail.fee());
        }
        requireAmountAllowed(instruction.amount(), rules, rail.maximum());
        checkDailyLimit(instruction, rules);
        if (authorizationRequired || instruction.amount().value().compareTo(rules.otpThreshold().value()) > 0) {
            boolean canSettle = instruction.source().balance().value()
                    .compareTo(instruction.amount().value().add(rail.fee().value())) >= 0;
            authorization.require(rail.fee(), canSettle);
        }
        if (consumeReview != null) {
            return posting.transferReviewed(instruction, rail.fee(), accountBalances, () -> consumeReview.accept(rail.fee()));
        }
        return posting.transfer(instruction, rail.fee(), accountBalances);
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Money quoteFee(Instruction instruction) {
        var rules = configuration.getTransferPolicies();
        var rail = rail(instruction.method(), rules);
        requireAmountAllowed(instruction.amount(), rules, rail.maximum());
        return rail.fee();
    }

    private static BankConfigurationService.RailPolicy rail(Method method, TransferPolicies rules) {
        return switch (method) {
            case ACCOUNT_IFSC -> rules.accountIfsc();
            case OWN_ACCOUNT -> rules.ownAccount();
            case UPI -> rules.upi();
        };
    }

    public static void requireAmountAllowed(Money amount, TransferPolicies rules, Money railMaximum) {
        if (amount.value().compareTo(rules.minimum().value()) < 0
                || amount.value().compareTo(rules.maximum().value()) > 0
                || amount.value().compareTo(railMaximum.value()) > 0) {
            throw limitsExceeded();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ScheduledResult executeScheduled(Instruction instruction, AccountBalances balances, Money authorizedFee,
                                            boolean otpAuthorized, Instant scheduledAt, Instant deadline,
                                            Supplier<Instant> databaseTime) {
        if (instruction.method() != Method.UPI) {
            throw new IllegalArgumentException("Scheduled transfers require UPI");
        }
        var rules = configuration.getTransferPolicies();
        var fee = rules.upi().fee();
        if (fee.value().compareTo(authorizedFee.value()) > 0) {
            return ScheduledResult.rejected("AUTHORIZED_FEE_EXCEEDED");
        }
        if (!otpAuthorized && instruction.amount().value().compareTo(rules.otpThreshold().value()) > 0) {
            return ScheduledResult.rejected("SCHEDULED_AUTHORIZATION_INSUFFICIENT");
        }
        try {
            requireAmountAllowed(instruction.amount(), rules, rules.upi().maximum());
        } catch (ApexBankException limit) {
            return ScheduledResult.rejected(limit.getErrorCode());
        }
        try {
            UUID event = posting.transfer(instruction, fee, balances, initial -> {
                Instant now = databaseTime.get();
                if (now.isBefore(scheduledAt)) {
                    throw new ScheduledRejection("SCHEDULE_NOT_DUE");
                }
                if (now.isAfter(deadline)) {
                    throw new ScheduledRejection("SCHEDULE_EXPIRED");
                }
                var current = new Instruction(initial.source(), initial.destination(), initial.method(), initial.amount(),
                        initial.remark(), now);
                try {
                    checkDailyLimit(current, rules);
                } catch (ApexBankException limit) {
                    throw new ScheduledRejection(limit.getErrorCode());
                }
                return current;
            });
            return new ScheduledResult(event, null);
        } catch (ScheduledRejection rejected) {
            // Posting permits only pre-mutation business rejections to cross its transactional proxy.
            return ScheduledResult.rejected(rejected.getMessage());
        }
    }

    public record ScheduledResult(UUID eventId, String rejection) {
        private static ScheduledResult rejected(String code) {
            return new ScheduledResult(null, code);
        }
    }

    static final class ScheduledRejection extends RuntimeException {
        ScheduledRejection(String code) {
            super(code);
        }
    }

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Receipt read(UUID eventId, UUID customerId) {
        return jdbc.sql("""
                SELECT f.transaction_reference, f.status, f.payment_method, f.amount, f.fee_amount,
                       f.transaction_at, f.remark, f.failure_reason, p.account_id AS source, d.account_id AS destination, d.display_snapshot AS destination_number,
                       d.account_ifsc_snapshot, d.account_holder_snapshot
                FROM financial_transaction f
                JOIN transaction_party p ON p.financial_transaction_id = f.id AND p.transfer_role = 'SOURCE'
                JOIN transaction_party d ON d.financial_transaction_id = f.id AND d.transfer_role = 'DESTINATION'
                WHERE f.id = :event AND f.transaction_type = 'ACCOUNT_TRANSFER' AND p.customer_id = :customer
                """).param("event", eventId).param("customer", customerId).query((row, index) -> new Receipt(
                row.getString("transaction_reference"), row.getString("status"), Method.valueOf(row.getString("payment_method")),
                row.getBigDecimal("amount"), row.getBigDecimal("fee_amount"),
                row.getObject("transaction_at", OffsetDateTime.class).toInstant(), row.getString("remark"),
                row.getString("failure_reason"), row.getObject("source", UUID.class), row.getObject("destination", UUID.class), row.getString("destination_number"),
                row.getString("account_ifsc_snapshot"), row.getString("account_holder_snapshot")))
                .single();
    }

    private void checkDailyLimit(Instruction instruction, TransferPolicies rules) {
        var day = instruction.timestamp().atZone(BUSINESS_ZONE).toLocalDate();
        var usage = jdbc.sql("""
                SELECT coalesce(sum(f.amount), 0) AS total, count(*) AS attempts
                FROM transaction_party p
                JOIN financial_transaction f ON f.id = p.financial_transaction_id
                WHERE p.customer_id = :customer AND p.transfer_role = 'SOURCE' AND f.transaction_type = 'ACCOUNT_TRANSFER' AND f.status = 'SUCCESS'
                    AND f.transaction_at >= :start AND f.transaction_at < :end
                """).param("customer", instruction.source().customerId())
                .param("start", day.atStartOfDay(BUSINESS_ZONE).toOffsetDateTime())
                .param("end", day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime())
                .query((row, index) -> new DailyUsage(row.getBigDecimal("total"), row.getLong("attempts"))).single();
        if (usage.total().add(instruction.amount().value()).compareTo(rules.dailyMaximum().value()) > 0
                || (rules.dailyCount() != null && usage.count() >= rules.dailyCount())) {
            throw limitsExceeded();
        }
    }

    private static ApexBankException limitsExceeded() {
        return new ApexBankException("TRANSFER_LIMIT_EXCEEDED", HttpStatus.CONFLICT, "The configured transfer limit was exceeded.");
    }

    public enum Method { ACCOUNT_IFSC, OWN_ACCOUNT, UPI }

    public record AccountSnapshot(UUID accountId, UUID customerId, UUID branchId, String accountNumber, String ifsc,
                                  String holderName, Money balance) {}

    public record Instruction(AccountSnapshot source, AccountSnapshot destination, Method method, Money amount,
                              String remark, Instant timestamp) {
        public Instruction {
            Objects.requireNonNull(source);
            Objects.requireNonNull(destination);
            Objects.requireNonNull(method);
            Objects.requireNonNull(timestamp);
            amount = Money.positive(amount.value());
            if (source.accountId().equals(destination.accountId())
                    || method == Method.OWN_ACCOUNT && !source.customerId().equals(destination.customerId())) {
                throw new IllegalArgumentException("Invalid transfer participants");
            }
        }
    }

    @FunctionalInterface
    public interface AccountBalances {
        void apply(Money debit, Money credit, Instant timestamp);
    }

    @FunctionalInterface
    public interface Authorization {
        void require(Money fee, boolean settle);
    }

    public record Receipt(String transactionReference, String status, Method transferMethod, BigDecimal amount,
                          BigDecimal feeAmount, Instant transactionAt, String remark, String failureReason,
                          UUID sourceAccountId, UUID destinationAccountId, String destinationNumber,
                          String destinationIfsc, String destinationHolder) {}

    private record DailyUsage(BigDecimal total, long count) {}
}
