package com.apexbank.modules.configuration.domain;

import com.apexbank.modules.configuration.domain.BankPolicyValues.AccountClosurePolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.AuthenticationCleanupPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.RequestCleanupPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.CustomerOtpPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.OpeningFundingPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.ScheduledPaymentPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.TransferPolicy;
import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

@Entity
@DynamicUpdate
@Table(name = "bank_configuration")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BankConfiguration {

    public static final short SINGLETON_ID = 1;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Short id;

    @Column(name = "otp_length", nullable = false)
    private int otpLength;

    @Column(name = "otp_validity_seconds", nullable = false)
    private int otpValiditySeconds;

    @Column(name = "otp_max_attempts", nullable = false)
    private int otpMaxAttempts;

    @Column(name = "otp_consumption_seconds", nullable = false)
    private int otpConsumptionSeconds;

    @Column(name = "otp_resend_cooldown_seconds", nullable = false)
    private int otpResendCooldownSeconds;

    @Column(name = "initial_trust_score")
    private Integer initialTrustScore;

    @Column(name = "initial_branch_funding", precision = 19, scale = 2)
    private BigDecimal initialBranchFunding;

    @Column(name = "initial_savings_account_funding")
    private BigDecimal initialSavingsAccountFunding;

    @Column(name = "initial_current_account_funding")
    private BigDecimal initialCurrentAccountFunding;

    @Column(name = "manager_deactivation_grace_days")
    private Integer managerDeactivationGraceDays;

    private Integer accountClosureRequestValidityHours;

    private int accountClosureCoolingDays;

    @Column(name = "money_request_validity_hours")
    private Integer moneyRequestValidityHours;

    @Column(name = "scheduled_payment_min_lead_seconds")
    private Integer scheduledPaymentMinLeadSeconds;

    @Column(name = "scheduled_payment_max_lead_seconds")
    private Integer scheduledPaymentMaxLeadSeconds;

    @Column(name = "scheduled_payment_max_amount")
    private BigDecimal scheduledPaymentMaxAmount;

    @Column(name = "scheduled_payment_max_count")
    private Integer scheduledPaymentMaxCount;

    private Integer maxBeneficiaries;
    private int maxCustomUpisPerAccount;

    private BigDecimal transferMinimum;
    private BigDecimal transferMaximum;
    private BigDecimal accountIfscMaximum;
    private BigDecimal ownAccountMaximum;
    private BigDecimal upiMaximum;
    private BigDecimal transferDailyMaximum;
    private Integer transferDailyCount;
    private BigDecimal transferOtpThreshold;
    private BigDecimal accountIfscFee;
    private BigDecimal ownAccountFee;
    private BigDecimal upiFee;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private DebitCardPolicy debitCardPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private CreditCardPolicy creditCardPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private TrustScorePolicy trustScorePolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private LoanValidityPolicy loanValidityPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private BranchTransferValidityPolicy branchTransferValidityPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private BranchFundingPolicy branchFundingPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private ProfileChangeValidityPolicy profileChangeValidityPolicy;

    @Column(nullable = false)
    private int notificationRetentionDays = 10;

    @Column(nullable = false)
    private int notificationCleanupIntervalHours = 24;

    @Column(nullable = false)
    private int statementGenerationHourIst;

    @Column(nullable = false)
    private int statementRequestRetentionDays = 7;

    @Column(nullable = false)
    private int authenticationCleanupHourIst = AuthenticationCleanupPolicy.DEFAULT_HOUR_IST;

    @Column(nullable = false)
    private int authenticationCleanupIntervalDays = AuthenticationCleanupPolicy.DEFAULT_INTERVAL_DAYS;

    @Column(nullable = false)
    private int requestCleanupHourIst = RequestCleanupPolicy.DEFAULT_HOUR_IST;

    @Column(nullable = false)
    private int requestCleanupIntervalDays = RequestCleanupPolicy.DEFAULT_INTERVAL_DAYS;

    @Column(nullable = false)
    private long configurationVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public void updateDebitCardPolicy(DebitCardPolicy policy, Instant now) {
        debitCardPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateCreditCardPolicy(CreditCardPolicy policy, Instant now) {
        creditCardPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateTrustScorePolicy(TrustScorePolicy policy, Instant now) {
        trustScorePolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateLoanValidityPolicy(LoanValidityPolicy policy, Instant now) {
        loanValidityPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateBranchTransferValidityPolicy(BranchTransferValidityPolicy policy, Instant now) {
        branchTransferValidityPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateBranchFundingPolicy(BranchFundingPolicy policy, Instant now) {
        branchFundingPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateProfileChangeValidityPolicy(ProfileChangeValidityPolicy policy, Instant now) {
        profileChangeValidityPolicy = Objects.requireNonNull(policy);
        advanceConfigurationVersion(now);
    }

    public void updateNotificationRetentionDays(int days, Instant now) {
        BankPolicyValues.range(days, 1, 365);
        notificationRetentionDays = days;
        advanceConfigurationVersion(now);
    }

    public void updateNotificationCleanupIntervalHours(int hours, Instant now) {
        BankPolicyValues.range(hours, 1, 168);
        notificationCleanupIntervalHours = hours;
        advanceConfigurationVersion(now);
    }

    public void updateStatementGenerationHourIst(int hour, Instant now) {
        BankPolicyValues.range(hour, 0, 5);
        statementGenerationHourIst = hour;
        advanceConfigurationVersion(now);
    }

    public void updateStatementRequestRetentionDays(int days, Instant now) {
        BankPolicyValues.range(days, 2, 30);
        statementRequestRetentionDays = days;
        advanceConfigurationVersion(now);
    }

    public void updateAuthenticationCleanupHourIst(int hour, Instant now) {
        BankPolicyValues.range(hour, 0, 23);
        authenticationCleanupHourIst = hour;
        advanceConfigurationVersion(now);
    }

    public void updateAuthenticationCleanupIntervalDays(int days, Instant now) {
        BankPolicyValues.range(days, 1, 30);
        authenticationCleanupIntervalDays = days;
        advanceConfigurationVersion(now);
    }

    public void updateRequestCleanupHourIst(int hour, Instant now) {
        BankPolicyValues.range(hour, 0, 23);
        requestCleanupHourIst = hour;
        advanceConfigurationVersion(now);
    }

    public void updateRequestCleanupIntervalDays(int days, Instant now) {
        BankPolicyValues.range(days, 1, 30);
        requestCleanupIntervalDays = days;
        advanceConfigurationVersion(now);
    }

    public void updateCustomerOtpPolicy(CustomerOtpPolicy policy, Instant now) {
        otpLength = policy.length();
        otpValiditySeconds = policy.validitySeconds();
        otpMaxAttempts = policy.maxAttempts();
        otpConsumptionSeconds = policy.consumptionSeconds();
        otpResendCooldownSeconds = policy.resendCooldownSeconds();
        advanceConfigurationVersion(now);
    }

    public void updateInitialTrustScore(int score, Instant now) {
        BankPolicyValues.range(score, 1, 100);
        initialTrustScore = score;
        advanceConfigurationVersion(now);
    }

    public void updateOpeningFundingPolicy(OpeningFundingPolicy policy, Instant now) {
        requireComplete(policy.complete());
        initialSavingsAccountFunding = policy.savings();
        initialCurrentAccountFunding = policy.current();
        advanceConfigurationVersion(now);
    }

    public void updateInitialBranchFunding(BigDecimal amount, Instant now) {
        initialBranchFunding = Money.positive(amount).value();
        advanceConfigurationVersion(now);
    }

    public void updateManagerDeactivationGraceDays(int days, Instant now) {
        BankPolicyValues.range(days, 15, 90);
        managerDeactivationGraceDays = days;
        advanceConfigurationVersion(now);
    }

    public void updateAccountClosurePolicy(AccountClosurePolicy policy, Instant now) {
        requireComplete(policy.requestValidityHours() != null);
        accountClosureRequestValidityHours = policy.requestValidityHours();
        accountClosureCoolingDays = policy.coolingDays();
        advanceConfigurationVersion(now);
    }

    public void updateMoneyRequestValidityHours(int hours, Instant now) {
        BankPolicyValues.range(hours, 1, Integer.MAX_VALUE);
        moneyRequestValidityHours = hours;
        advanceConfigurationVersion(now);
    }

    public void updateScheduledPaymentPolicy(ScheduledPaymentPolicy policy, Instant now) {
        requireComplete(policy.complete());
        scheduledPaymentMinLeadSeconds = policy.minimumLeadSeconds();
        scheduledPaymentMaxLeadSeconds = policy.maximumLeadSeconds();
        scheduledPaymentMaxAmount = policy.maximumAmount();
        scheduledPaymentMaxCount = policy.maximumCount();
        advanceConfigurationVersion(now);
    }

    public void updateMaxBeneficiaries(int count, Instant now) {
        BankPolicyValues.range(count, 1, Integer.MAX_VALUE);
        maxBeneficiaries = count;
        advanceConfigurationVersion(now);
    }

    public void updateMaxCustomUpisPerAccount(int count, Instant now) {
        BankPolicyValues.range(count, 1, Integer.MAX_VALUE);
        maxCustomUpisPerAccount = count;
        advanceConfigurationVersion(now);
    }

    public void updateTransferPolicy(TransferPolicy policy, Instant now) {
        requireComplete(policy.complete());
        policy.validateBounds();
        transferMinimum = policy.minimum();
        transferMaximum = policy.maximum();
        transferDailyMaximum = policy.dailyMaximum();
        transferDailyCount = policy.dailyCount();
        transferOtpThreshold = policy.otpThreshold();
        accountIfscMaximum = policy.accountIfsc().maximum();
        accountIfscFee = policy.accountIfsc().fee();
        ownAccountMaximum = policy.ownAccount().maximum();
        ownAccountFee = policy.ownAccount().fee();
        upiMaximum = policy.upi().maximum();
        upiFee = policy.upi().fee();
        advanceConfigurationVersion(now);
    }

    private static void requireComplete(boolean complete) {
        if (!complete) {
            throw new IllegalArgumentException("Policy is incomplete");
        }
    }

    private void advanceConfigurationVersion(Instant now) {
        configurationVersion = Math.incrementExact(configurationVersion);
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }
}
