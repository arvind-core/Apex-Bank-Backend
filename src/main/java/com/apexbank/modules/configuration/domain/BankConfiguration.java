package com.apexbank.modules.configuration.domain;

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

    private void advanceConfigurationVersion(Instant now) {
        configurationVersion = Math.incrementExact(configurationVersion);
        updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
    }
}
