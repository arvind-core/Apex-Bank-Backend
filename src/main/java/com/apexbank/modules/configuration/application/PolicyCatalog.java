package com.apexbank.modules.configuration.application;

import static com.apexbank.modules.configuration.application.DebitCardConfiguration.*;

import com.apexbank.modules.configuration.domain.BankConfiguration;
import com.apexbank.modules.configuration.domain.BankPolicyValues.AccountClosurePolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.CustomerOtpPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.OpeningFundingPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.Rail;
import com.apexbank.modules.configuration.domain.BankPolicyValues.ScheduledPaymentPolicy;
import com.apexbank.modules.configuration.domain.BankPolicyValues.TransferPolicy;
import com.apexbank.modules.configuration.domain.BranchFundingPolicy;
import com.apexbank.modules.configuration.domain.BranchTransferValidityPolicy;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.domain.LoanValidityPolicy;
import com.apexbank.modules.configuration.domain.ProfileChangeValidityPolicy;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;

/** Explicit boundary between persisted configuration and the Admin API. */
public final class PolicyCatalog {
    private static final BigDecimal MAX_MONEY = new BigDecimal("99999999999999999.99");
    private static final int MAX_INT = Integer.MAX_VALUE;
    private static final List<String> ACTIVATION = List.of("SESSION", "EMAIL_OTP");
    private static final Field WEIGHT = integer("points", 0, 100);
    private static final Field PENALTY = integer("points", -100, 0);
    private static final Field DAYS = positiveInteger("days");
    private static final Field HOURS = positiveInteger("hours");
    private static final Field SECONDS = positiveInteger("seconds");
    private static final Field COUNT = positiveInteger("count");
    private static final Field INR = money(true);
    private static final Field NONNEGATIVE_INR = money(false);
    private static final Field PERCENTAGE = decimal("percent", BigDecimal.ZERO, BigDecimal.valueOf(100), 4);
    private static final Field BOOLEAN = new Field("BOOLEAN", null, null, null, null, false, List.of());
    private static final Field VERIFICATION = new Field("ENUM", null, null, null, null, false, ACTIVATION);
    private static final Field PIN_LENGTH = integer("digits", 4, 12);
    private static final Field ATTEMPTS = integer("attempts", 1, 10);
    private static final Field VALIDITY_DAYS = integer("days", 1, 90);

    private static final Category DEBIT = new Category(CATEGORY, "Debit Cards");
    private static final Category CREDIT = new Category(CREDIT_CATEGORY, "Credit Cards");
    private static final Category TRUST = new Category(TRUST_SCORE_CATEGORY, "Trust Score");
    private static final Category LOANS = new Category(LOAN_CATEGORY, "Loans");
    private static final Category BRANCH_TRANSFERS = new Category(BRANCH_TRANSFER_CATEGORY, "Branch Transfers");
    private static final Category FUNDING = new Category(BRANCH_FUNDING_CATEGORY, "Branch Funding");
    private static final Category PROFILE = new Category(PROFILE_CHANGE_CATEGORY, "Profile Changes");
    private static final Category STATEMENTS = new Category("statements", "Statements");
    private static final Category NOTIFICATIONS = new Category("notifications", "Notifications");
    private static final Category AUTHENTICATION = new Category("authentication", "Authentication");
    private static final Category REQUEST_CLEANUP = new Category("request-cleanup", "Request Cleanup");
    private static final Category ACCOUNTS = new Category("accounts", "Accounts");

    private static final List<Definition<?>> POLICIES = List.of(
            established(KEY, DEBIT, DebitCardPolicy.class, BankConfiguration::getDebitCardPolicy, BankConfiguration::updateDebitCardPolicy,
                    "Debit card policy", "Eligibility, issuance defaults, limit approval, PIN policy, purchase verification and fees.",
                    debitFields(), List.of("Each minimum ≤ defaultAmount ≤ maximum.",
                            "For each region the transaction default fits the monthly default and the transaction minimum fits the monthly maximum."),
                    "Applies to issuance and subsequent card actions. Stored expiry and limits are preserved."),
            established(CREDIT_KEY, CREDIT, CreditCardPolicy.class, BankConfiguration::getCreditCardPolicy, BankConfiguration::updateCreditCardPolicy,
                    "Credit card policy", "Eligibility, issuance, credit limits, security, billing, purchase fees and rewards.",
                    creditFields(), List.of("Minimum age ≤ maximum age. Minimum credit limit ≤ initial credit limit ≤ maximum credit limit.",
                            "Reward category keys match [A-Z][A-Z0-9_]{0,39} and the rate map must be nonempty.",
                            "Reward rates and conversion must fit the supported points and INR ranges at the maximum credit limit."),
                    "Applies to new applications, card actions, eligible billing events and newly earned rewards."),
            established(TRUST_SCORE_KEY, TRUST, TrustScorePolicy.class, BankConfiguration::getTrustScorePolicy, BankConfiguration::updateTrustScorePolicy,
                    "Trust Score weights", "Weights for credit-card statement and future loan outcomes.",
                    List.of(at("statementPaidInFull", WEIGHT), at("statementMinimumMet", WEIGHT),
                            at("statementMinimumMissed", PENALTY), at("installmentPaidOnTime", WEIGHT),
                            at("installmentMissed", PENALTY), at("loanPaidOffCleanly", WEIGHT)), List.of(),
                    "Applies to card statements, loan installments and clean loan payoff by their effective cutoff. Previously recorded decisions are preserved."),
            established(LOAN_VALIDITY_KEY, LOANS, LoanValidityPolicy.class, BankConfiguration::getLoanValidityPolicy, BankConfiguration::updateLoanValidityPolicy,
                    "Loan validity periods", "Validity in days for new loan applications and revised offers.",
                    List.of(at("applicationValidityDays", VALIDITY_DAYS), at("revisedOfferValidityDays", VALIDITY_DAYS)),
                    List.of(), "Stored application and offer deadlines are preserved."),
            established(BRANCH_TRANSFER_KEY, BRANCH_TRANSFERS, BranchTransferValidityPolicy.class, BankConfiguration::getBranchTransferValidityPolicy, BankConfiguration::updateBranchTransferValidityPolicy,
                    "Branch transfer validity", "Validity in days for new account branch transfer requests.",
                    List.of(at("validityDays", VALIDITY_DAYS)), List.of(), "Stored transfer request deadlines are preserved."),
            established(BRANCH_FUNDING_KEY, FUNDING, BranchFundingPolicy.class, BankConfiguration::getBranchFundingPolicy, BankConfiguration::updateBranchFundingPolicy,
                    "Branch funding limits", "Minimum and maximum INR amounts for additional branch funding requests and grants.",
                    List.of(at("minimum", INR), at("maximum", INR)), List.of("Minimum ≤ maximum."),
                    "Applies to new requests and grants. Posted principal and stored request terms are preserved."),
            established(PROFILE_CHANGE_KEY, PROFILE, ProfileChangeValidityPolicy.class, BankConfiguration::getProfileChangeValidityPolicy, BankConfiguration::updateProfileChangeValidityPolicy,
                    "Profile change validity", "Validity in days for new profile change requests.",
                    List.of(at("validityDays", VALIDITY_DAYS)), List.of(), "Stored request deadlines are preserved."),
            new Definition<>("customerOtpPolicy", AUTHENTICATION, CustomerOtpPolicy.class,
                    row -> new CustomerOtpPolicy(row.getOtpLength(), row.getOtpValiditySeconds(), row.getOtpMaxAttempts(),
                            row.getOtpConsumptionSeconds(), row.getOtpResendCooldownSeconds()), BankConfiguration::updateCustomerOtpPolicy, value -> true,
                    "Customer OTP policy", "Length, lifetime, attempts, consumption window and resend cooldown.",
                    "OBJECT", true, false, "Applies to customer OTP issuance and checks that resolve the active policy.",
                    List.of(at("length", integer("digits", 4, 8)), at("validitySeconds", integer("seconds", 30, 900)),
                            at("maxAttempts", ATTEMPTS), at("consumptionSeconds", integer("seconds", 30, 600)),
                            at("resendCooldownSeconds", integer("seconds", 1, 899))),
                    List.of("Resend cooldown must be shorter than validity.")),
            scalar("authenticationCleanupHourIst", AUTHENTICATION, Integer.class,
                    BankConfiguration::getAuthenticationCleanupHourIst, BankConfiguration::updateAuthenticationCleanupHourIst,
                    "Authentication cleanup hour", "Hour of day in Asia/Kolkata.",
                    "Applies to future cleanup passes. Stored expiry deadlines are preserved.", integer("hour-of-day", 0, 23)),
            scalar("authenticationCleanupIntervalDays", AUTHENTICATION, Integer.class,
                    BankConfiguration::getAuthenticationCleanupIntervalDays, BankConfiguration::updateAuthenticationCleanupIntervalDays,
                    "Authentication cleanup interval", "Calendar days between cleanup passes.",
                    "Applies to future cleanup passes. Stored expiry deadlines are preserved.", integer("days", 1, 30)),
            scalar("requestCleanupHourIst", REQUEST_CLEANUP, Integer.class,
                    BankConfiguration::getRequestCleanupHourIst, BankConfiguration::updateRequestCleanupHourIst,
                    "Request cleanup hour", "Hour of day in Asia/Kolkata.",
                    "Applies to future cleanup passes. Stored request deadlines are preserved.", integer("hour-of-day", 0, 23)),
            scalar("requestCleanupIntervalDays", REQUEST_CLEANUP, Integer.class,
                    BankConfiguration::getRequestCleanupIntervalDays, BankConfiguration::updateRequestCleanupIntervalDays,
                    "Request cleanup interval", "Calendar days between cleanup passes.",
                    "Applies to future cleanup passes. Stored request deadlines are preserved.", integer("days", 1, 30)),
            scalar("initialTrustScore", TRUST, Integer.class, BankConfiguration::getInitialTrustScore, BankConfiguration::updateInitialTrustScore,
                    "Initial Trust Score", "Starting score assigned at registration.", "Existing customers keep their scores.",
                    integer("points", 1, 100)),
            new Definition<>("openingFundingPolicy", ACCOUNTS, OpeningFundingPolicy.class,
                    row -> row.getInitialSavingsAccountFunding() == null && row.getInitialCurrentAccountFunding() == null ? null
                            : new OpeningFundingPolicy(row.getInitialSavingsAccountFunding(), row.getInitialCurrentAccountFunding()),
                    BankConfiguration::updateOpeningFundingPolicy, OpeningFundingPolicy::complete, "Account opening funding", "Initial INR funding for Savings and Current accounts.",
                    "OBJECT", true, true, "Each account type can be opened only when its own amount is configured.",
                    List.of(at("savings", INR), at("current", INR)), List.of()),
            scalar("initialBranchFunding", FUNDING, BigDecimal.class, BankConfiguration::getInitialBranchFunding, BankConfiguration::updateInitialBranchFunding,
                    "Initial branch funding", "Initial INR allocation for a newly created branch.",
                    "Existing branch allocations are preserved.", INR),
            scalar("managerDeactivationGraceDays", new Category("branch-operations", "Branch Operations"), Integer.class,
                    BankConfiguration::getManagerDeactivationGraceDays, BankConfiguration::updateManagerDeactivationGraceDays,
                    "Manager deactivation grace period", "Grace in days when a Manager deactivation deadline is scheduled.",
                    "Existing deadlines are preserved.", integer("days", 15, 90)),
            new Definition<>("accountClosurePolicy", ACCOUNTS, AccountClosurePolicy.class,
                    row -> new AccountClosurePolicy(row.getAccountClosureRequestValidityHours(), row.getAccountClosureCoolingDays()),
                    BankConfiguration::updateAccountClosurePolicy, value -> value.requestValidityHours() != null, "Account closure policy", "Request validity and approval cooling period.",
                    "OBJECT", true, true, "Applies at request creation or approval respectively. Stored deadlines are preserved.",
                    List.of(at("requestValidityHours", HOURS), at("coolingDays", DAYS)), List.of()),
            scalar("moneyRequestValidityHours", new Category("money-requests", "Money Requests"), Integer.class,
                    BankConfiguration::getMoneyRequestValidityHours, BankConfiguration::updateMoneyRequestValidityHours, "Money request validity", "Validity in hours for new money requests.",
                    "Stored request deadlines are preserved.", HOURS),
            new Definition<>("scheduledPaymentPolicy", new Category("scheduled-payments", "Scheduled Payments"), ScheduledPaymentPolicy.class,
                    PolicyCatalog::scheduled, BankConfiguration::updateScheduledPaymentPolicy, ScheduledPaymentPolicy::complete, "Scheduled payment policy",
                    "Lead-time bounds, maximum amount and maximum outstanding schedules per customer.", "OBJECT", true, true,
                    "Applies when scheduling new payments. Existing schedules retain their stored execution window.",
                    List.of(at("minimumLeadSeconds", SECONDS), at("maximumLeadSeconds", SECONDS), at("maximumAmount", INR),
                            at("maximumCount", COUNT)), List.of("Minimum lead time ≤ maximum lead time.")),
            scalar("maxBeneficiaries", new Category("beneficiaries", "Beneficiaries"), Integer.class,
                    BankConfiguration::getMaxBeneficiaries, BankConfiguration::updateMaxBeneficiaries, "Maximum beneficiaries", "Maximum beneficiaries per customer.",
                    "Applies when adding a beneficiary. Existing beneficiaries are preserved.", COUNT),
            scalar("maxCustomUpisPerAccount", new Category("upi", "UPI"), Integer.class,
                    BankConfiguration::getMaxCustomUpisPerAccount, BankConfiguration::updateMaxCustomUpisPerAccount, "Maximum custom UPIs", "Maximum custom UPI identities per account.",
                    "Applies when creating a custom UPI identity. Existing identities are preserved.", COUNT),
            scalar("statementGenerationHourIst", STATEMENTS, Integer.class,
                    BankConfiguration::getStatementGenerationHourIst, BankConfiguration::updateStatementGenerationHourIst,
                    "Statement generation hour", "Nightly generation hour in Asia/Kolkata.",
                    "New requests use this hour when storing their generation slot.", integer("hour-of-day", 0, 5)),
            scalar("statementRequestRetentionDays", STATEMENTS, Integer.class,
                    BankConfiguration::getStatementRequestRetentionDays, BankConfiguration::updateStatementRequestRetentionDays,
                    "Statement request retention", "Days to retain temporary request metadata after completion.",
                    "New requests snapshot this duration. File expiry and cooldown are fixed.", integer("days", 2, 30)),
            scalar("notificationRetentionDays", NOTIFICATIONS, Integer.class,
                    BankConfiguration::getNotificationRetentionDays, BankConfiguration::updateNotificationRetentionDays,
                    "Notification retention", "Retention in whole days for newly created notifications.",
                    "Stored expiry dates are preserved.", integer("days", 1, 365)),
            new Definition<>("notificationCleanupIntervalHours", NOTIFICATIONS, Integer.class,
                    BankConfiguration::getNotificationCleanupIntervalHours, BankConfiguration::updateNotificationCleanupIntervalHours,
                    value -> true, "Notification cleanup interval", "Hours between bounded cleanup runs.",
                    "INTEGER", true, false, "Applies to the next cleanup eligibility check.",
                    List.of(at("$", integer("hours", 1, 168))), List.of()),
            new Definition<>("transferPolicy", new Category("transactions", "Transactions"), TransferPolicy.class,
                    PolicyCatalog::transfer, BankConfiguration::updateTransferPolicy, value -> {
                        value.validateBounds();
                        return value.complete();
                    }, "Transfer policy",
                    "Global and per-rail limits, daily caps, fees and OTP threshold.", "OBJECT", true, false,
                    "Applies to transfer decisions, including scheduled execution within its authorized fee and OTP terms.",
                    transferFields(), List.of("Minimum ≤ global maximum, daily maximum and each explicit rail maximum.",
                            "A null rail maximum uses the global maximum. A null daily count means no count cap.",
                            "Global and rail maxima both apply. Daily caps use the Asia/Kolkata business date."))
    );

    private PolicyCatalog() {}

    public static List<Category> categories() {
        return POLICIES.stream().map(Definition::category).distinct().toList();
    }

    static List<Definition<?>> definitions() {
        return POLICIES;
    }

    static List<Definition<?>> inCategory(String category) {
        var matches = POLICIES.stream().filter(policy -> policy.category().slug().equals(category)).toList();
        if (matches.isEmpty()) {
            throw notFound();
        }
        return matches;
    }

    static Definition<?> require(String key) {
        return POLICIES.stream().filter(policy -> policy.key().equals(key)).findFirst().orElseThrow(PolicyCatalog::notFound);
    }

    public static Class<?> writableType(String key) {
        return require(key).type();
    }

    public static List<FieldConstraint> typedUpdateFields(String key) {
        var policy = require(key);
        return policy.strictUpdate() ? policy.fields() : List.of();
    }

    public static Object normalizeTypedUpdate(String key, Object value, Long version, String reason) {
        var policy = require(key);
        if (!policy.type().isInstance(value) || version == null || version < 0 || reason == null
                || reason.codePointCount(0, reason.length()) > 500
                || reason.codePoints().allMatch(character -> Character.isWhitespace(character) || Character.isSpaceChar(character))
                || reason.codePoints().anyMatch(PolicyCatalog::unsafeReasonCharacter)) {
            throw invalidValue();
        }
        try {
            return policy.validate(value);
        } catch (IllegalArgumentException invalid) {
            throw invalidValue();
        }
    }

    static ApexBankException invalidValue() {
        return new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                "Provide a complete policy with valid values, an expected version and a reason.");
    }

    private static boolean unsafeReasonCharacter(int character) {
        return switch (Character.getType(character)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE,
                    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CONFIGURATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Configuration was not found.");
    }

    private static <T> Definition<T> established(String key, Category category, Class<T> type, Function<BankConfiguration, T> read,
                                                 PolicyWriter<T> writer, String displayName, String description, List<FieldConstraint> fields,
                                                 List<String> rules, String effect) {
        return new Definition<>(key, category, type, read, writer, value -> true, displayName, description, "OBJECT", false, true,
                effect, fields, rules);
    }

    private static <T extends Number> Definition<T> scalar(String key, Category category, Class<T> type,
                                                            Function<BankConfiguration, T> read, PolicyWriter<T> writer,
                                                            String displayName, String description, String effect, Field field) {
        return new Definition<>(key, category, type, read, writer, value -> true, displayName, description,
                field.inputType(), true, true, effect, List.of(at("$", field)), List.of());
    }

    private static List<FieldConstraint> debitFields() {
        var fields = new ArrayList<>(List.of(at("savingsEligible", BOOLEAN), at("currentEligible", BOOLEAN),
                at("expiryDays", DAYS), at("activationVerification", VERIFICATION), at("pinLength", PIN_LENGTH),
                at("maxPinAttempts", ATTEMPTS), at("pinBlockSeconds", SECONDS),
                at("requireManagerApprovalForLimitIncrease", BOOLEAN.optional()), at("limitRequestValidityHours", HOURS.optional()),
                at("internationalPurchaseFeeRate", PERCENTAGE.optional()), at("requirePurchaseOtp", BOOLEAN.optional())));
        for (String path : List.of("domesticTransaction", "domesticMonthly", "internationalTransaction", "internationalMonthly")) {
            fields.add(at(path + ".minimum", NONNEGATIVE_INR));
            fields.add(at(path + ".defaultAmount", NONNEGATIVE_INR));
            fields.add(at(path + ".maximum", NONNEGATIVE_INR));
        }
        return List.copyOf(fields);
    }

    private static List<FieldConstraint> creditFields() {
        return List.of(at("minimumAge", integer("years", 0, MAX_INT)), at("maximumAge", integer("years", 0, MAX_INT)),
                at("minimumTrustScore", integer("points", 1, 100)), at("maximumCards", COUNT),
                at("applicationValidityHours", HOURS), at("expiryDays", DAYS), at("limitRequestValidityHours", HOURS),
                at("requireManagerApprovalForLimitIncrease", BOOLEAN), at("internationalPurchaseFeeRate", PERCENTAGE.optional()),
                at("creditLimit.minimum", INR), at("creditLimit.initial", INR), at("creditLimit.maximum", INR),
                at("security.activationVerification", VERIFICATION), at("security.pinLength", PIN_LENGTH),
                at("security.maxPinAttempts", ATTEMPTS), at("security.pinBlockSeconds", SECONDS),
                at("security.requirePurchaseOtp", BOOLEAN), at("security.requirePaymentOtp", BOOLEAN.optional()),
                at("billing.statementDay", integer("day-of-month", 1, 31)), at("billing.dueDateOffsetDays", DAYS),
                at("billing.minimumDuePercentage", PERCENTAGE.optional()), at("billing.monthlyInterestRate", PERCENTAGE.optional()),
                at("billing.lateFee", NONNEGATIVE_INR.optional()), at("rewards", new Field("OBJECT", null, null, null, null, true, List.of())),
                at("rewards.expiryDays", DAYS), at("rewards.inrPerPoint", decimal("INR/point", new BigDecimal("0.01"), MAX_MONEY, 2).optional()),
                at("rewards.pointsPerRupee.*", decimal("points/INR", BigDecimal.ZERO, MAX_MONEY.movePointLeft(2), 4)));
    }

    private static List<FieldConstraint> transferFields() {
        return List.of(at("minimum", INR), at("maximum", INR), at("dailyMaximum", INR), at("dailyCount", COUNT.optional()),
                at("otpThreshold", NONNEGATIVE_INR), at("accountIfsc.maximum", INR.optional()), at("accountIfsc.fee", NONNEGATIVE_INR),
                at("ownAccount.maximum", INR.optional()), at("ownAccount.fee", NONNEGATIVE_INR),
                at("upi.maximum", INR.optional()), at("upi.fee", NONNEGATIVE_INR));
    }

    private static ScheduledPaymentPolicy scheduled(BankConfiguration row) {
        Integer min = row.getScheduledPaymentMinLeadSeconds();
        Integer max = row.getScheduledPaymentMaxLeadSeconds();
        BigDecimal amount = row.getScheduledPaymentMaxAmount();
        Integer count = row.getScheduledPaymentMaxCount();
        return min == null && max == null && amount == null && count == null ? null
                : new ScheduledPaymentPolicy(min, max, amount, count);
    }

    private static TransferPolicy transfer(BankConfiguration row) {
        return new TransferPolicy(row.getTransferMinimum(), row.getTransferMaximum(), row.getTransferDailyMaximum(),
                row.getTransferDailyCount(), row.getTransferOtpThreshold(), new Rail(row.getAccountIfscMaximum(), row.getAccountIfscFee()),
                new Rail(row.getOwnAccountMaximum(), row.getOwnAccountFee()), new Rail(row.getUpiMaximum(), row.getUpiFee()));
    }

    private static void range(Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw new IllegalArgumentException("Policy value is outside its permitted range");
        }
    }

    private static Field positiveInteger(String unit) {
        return integer(unit, 1, MAX_INT);
    }

    private static Field integer(String unit, int minimum, int maximum) {
        return new Field("INTEGER", unit, BigDecimal.valueOf(minimum), BigDecimal.valueOf(maximum), 0, false, List.of());
    }

    private static Field money(boolean positive) {
        return decimal("INR", positive ? new BigDecimal("0.01") : BigDecimal.ZERO, MAX_MONEY, 2);
    }

    private static Field decimal(String unit, BigDecimal minimum, BigDecimal maximum, int scale) {
        return new Field("DECIMAL", unit, minimum, maximum, scale, false, List.of());
    }

    private static FieldConstraint at(String path, Field field) {
        return new FieldConstraint(path, field.inputType(), field.unit(), field.minimum(), field.maximum(),
                field.fractionalDigits(), field.optionalValue(), field.options());
    }

    @FunctionalInterface
    interface PolicyWriter<T> {
        void write(BankConfiguration configuration, T policy, Instant now);
    }

    record Definition<T>(String key, Category category, Class<T> type, Function<BankConfiguration, T> read,
                         PolicyWriter<T> writer, Predicate<T> complete, String displayName, String description, String inputType,
                         boolean strictUpdate, boolean affectsFutureOperationsOnly, String effect,
                         List<FieldConstraint> fields, List<String> rules) {
        Object validate(Object candidate) {
            T value = type.cast(candidate);
            if (!complete.test(value)) {
                throw new IllegalArgumentException("Policy is incomplete");
            }
            if (value instanceof BigDecimal amount) {
                return Money.positive(amount).value();
            }
            if (value instanceof Integer count) {
                var constraint = fields.getFirst();
                range(count, constraint.minimum().intValueExact(), constraint.maximum().intValueExact());
            }
            return value;
        }

        void write(BankConfiguration configuration, Object value, Instant now) {
            writer.write(configuration, type.cast(value), now);
        }

        PolicyView view(BankConfiguration row) {
            T value = null;
            State state;
            try {
                value = read.apply(row);
                if (value instanceof Number) {
                    value = type.cast(validate(value));
                }
                state = value == null ? State.UNCONFIGURED : complete.test(value) ? State.CONFIGURED : State.PARTIAL;
            } catch (IllegalArgumentException invalid) {
                value = null;
                state = State.INVALID;
            }
            return new PolicyView(key, category.slug(), displayName, description, inputType, true, affectsFutureOperationsOnly,
                    row.getConfigurationVersion(), value, state, effect, fields, rules);
        }
    }

    private record Field(String inputType, String unit, BigDecimal minimum, BigDecimal maximum,
                         Integer fractionalDigits, boolean optionalValue, List<String> options) {
        Field optional() {
            return new Field(inputType, unit, minimum, maximum, fractionalDigits, true, options);
        }
    }

    public record Category(String slug, String displayName) {}
    public enum State { CONFIGURED, UNCONFIGURED, PARTIAL, INVALID }
    public record FieldConstraint(String path, String inputType, String unit, BigDecimal minimum, BigDecimal maximum,
                                  Integer fractionalDigits, boolean optional, List<String> options) {}
    public record PolicyView(String settingKey, String category, String displayName, String description, String inputType,
                             boolean configurable, boolean affectsFutureOperationsOnly, long version, Object value,
                             State state, String effect, List<FieldConstraint> fields, List<String> rules) {}

}
