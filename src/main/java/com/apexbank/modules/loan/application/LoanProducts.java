package com.apexbank.modules.loan.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.loan.domain.LoanProduct;
import com.apexbank.modules.loan.domain.LoanProductDetails;
import com.apexbank.modules.loan.domain.LoanRepaymentSchedule;
import com.apexbank.modules.loan.domain.LoanTerms;
import com.apexbank.modules.loan.infrastructure.persistence.LoanProductReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanProductRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class LoanProducts {
    static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    static final Duration RETENTION = Duration.ofDays(1);

    private final CurrentIdentityService identities;
    private final LoanProductRepository products;
    private final LoanProductReadStore reads;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductPage customerList(AuthenticatedIdentity actor, int page, int size) {
        identities.requireEligibleCustomer(actor);
        return list(true, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductPage adminList(AuthenticatedIdentity actor, Boolean active, int page, int size) {
        identities.requireEligibleAdmin(actor);
        return list(active, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LoanProductDetails customerGet(AuthenticatedIdentity actor, UUID id) {
        identities.requireEligibleCustomer(actor);
        return activeProduct(id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LoanProductDetails adminGet(AuthenticatedIdentity actor, UUID id) {
        identities.requireEligibleAdmin(actor);
        return reads.find(id).orElseThrow(LoanProducts::notFound);
    }

    @Transactional
    public LoanProductDetails create(AuthenticatedIdentity actor, String code, Edit edit, String key) {
        UUID admin = identities.lockEligibleAdmin(actor);
        String normalized = code.strip().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z0-9][A-Z0-9_-]{0,47}")) {
            throw invalid();
        }
        var fingerprint = edit.fingerprint("LoanProductCreate").text("code", normalized).build();
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(admin, "CREATE_LOAN_PRODUCT"), key,
                fingerprint, RETENTION, () -> {
                    var product = LoanProduct.create(normalized, requiredText(edit.name()),
                            value(edit.description(), ""), value(edit.active(), false), edit.terms(null),
                            clock.instant().truncatedTo(ChronoUnit.MICROS));
                    try {
                        products.saveAndFlush(product);
                    } catch (DataIntegrityViolationException conflict) {
                        if (conflict.getCause() instanceof ConstraintViolationException constraint
                                && "uk_loan_product_code".equals(constraint.getConstraintName())) {
                            throw new ApexBankException("LOAN_PRODUCT_CODE_EXISTS", HttpStatus.CONFLICT,
                                    "A loan product already uses this code.");
                        }
                        throw conflict;
                    }
                    audit.recordActorEvent(admin, "ADMIN", null, "LOAN_PRODUCT_CREATED", "LOAN_PRODUCT",
                            product.getId().toString(), null, auditState(product), null);
                    return snapshot(product);
                });
        return json.readValue(retained.payload(), LoanProductDetails.class);
    }

    @Transactional
    public LoanProductDetails update(AuthenticatedIdentity actor, UUID id, long expectedVersion, Edit edit, String key) {
        UUID admin = identities.lockEligibleAdmin(actor);
        if (expectedVersion < 1) {
            throw invalid();
        }
        var fingerprint = edit.fingerprint("LoanProductUpdate").uuid("productId", id)
                .longValue("expectedVersion", expectedVersion).build();
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(admin, "UPDATE_LOAN_PRODUCT"), key,
                fingerprint, RETENTION, () -> {
                    var product = products.lockById(id).orElseThrow(LoanProducts::notFound);
                    if (product.getVersion() != expectedVersion) {
                        throw new ApexBankException("CONFIGURATION_VERSION_CONFLICT", HttpStatus.CONFLICT,
                                "The loan product version has changed.");
                    }
                    var previous = auditState(product);
                    product.revise(value(edit.name(), product.getName()), value(edit.description(), product.getDescription()),
                            value(edit.active(), product.isActive()), edit.terms(product.getTerms()),
                            clock.instant().truncatedTo(ChronoUnit.MICROS));
                    audit.recordActorEvent(admin, "ADMIN", null, "LOAN_PRODUCT_UPDATED", "LOAN_PRODUCT",
                            id.toString(), previous, auditState(product), null);
                    return snapshot(product);
                });
        return json.readValue(retained.payload(), LoanProductDetails.class);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preview preview(AuthenticatedIdentity actor, UUID id, BigDecimal amount, int months) {
        identities.requireEligibleCustomer(actor);
        var product = activeProduct(id);
        LocalDate assumedDisbursementDate = LocalDate.now(clock.withZone(BUSINESS_ZONE));
        var schedule = quote(product.terms(), amount, months, assumedDisbursementDate);
        return new Preview(id, product.version(), assumedDisbursementDate, schedule.installments().getFirst().dueDate(),
                months, product.terms().annualInterestRate(), schedule.grossAmount(), schedule.processingFee(),
                schedule.netProceeds(), schedule.regularEmi(), schedule.finalEmi(), schedule.totalInterest(),
                schedule.totalInstallmentsPayable());
    }

    static LoanRepaymentSchedule quote(LoanTerms terms, BigDecimal amount, int months, LocalDate date) {
        BigDecimal principal;
        try {
            principal = LoanTerms.amount(amount, 1, 10_000_000);
        } catch (IllegalArgumentException invalidAmount) {
            throw amountOutOfRange();
        }
        if (!terms.permitsAmount(principal)) {
            throw amountOutOfRange();
        }
        if (!terms.permitsTenure(months)) {
            throw new ApexBankException("LOAN_TENURE_OUT_OF_RANGE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Tenure is outside the loan product limits.");
        }
        try {
            return LoanRepaymentSchedule.calculate(principal, months, terms.annualInterestRate(),
                    terms.processingFeeRate(), date);
        } catch (IllegalArgumentException infeasible) {
            throw new ApexBankException("LOAN_INSTALLMENTS_INFEASIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The requested terms cannot produce a valid installment schedule.");
        }
    }

    private static ApexBankException amountOutOfRange() {
        return new ApexBankException("LOAN_AMOUNT_OUT_OF_RANGE", HttpStatus.UNPROCESSABLE_CONTENT,
                "Amount is outside the loan product limits or has unsupported precision.");
    }

    private LoanProductDetails activeProduct(UUID id) {
        return reads.find(id).filter(LoanProductDetails::active).orElseThrow(LoanProducts::notFound);
    }

    private ProductPage list(Boolean active, int page, int size) {
        if (page < 0 || page > 10_000 || size < 1 || size > 100) {
            throw invalid();
        }
        var items = reads.list(active, size + 1, (long) page * size);
        return new ProductPage(items.stream().limit(size).toList(), page, size, items.size() > size);
    }

    private Snapshot snapshot(LoanProduct product) {
        return new Snapshot(product.getId(), json.writeValueAsString(LoanProductDetails.from(product)));
    }

    private static AuditState auditState(LoanProduct product) {
        return AuditState.loanProduct(product.getVersion(), product.isActive());
    }

    private static ApexBankException notFound() {
        return new ApexBankException("LOAN_PRODUCT_NOT_FOUND", HttpStatus.NOT_FOUND, "Loan product was not found.");
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Provide valid loan product values.");
    }

    private static String requiredText(String value) {
        if (value == null || value.isBlank()) {
            throw invalid();
        }
        return value;
    }

    private static <T> T value(T value, T fallback) {
        return value == null ? fallback : value;
    }

    public record ProductPage(List<LoanProductDetails> content, int page, int pageSize, boolean hasNext) {}

    public record Preview(UUID productId, long productVersion, LocalDate assumedDisbursementDate, LocalDate firstDueDate,
                          int tenureMonths, BigDecimal annualInterestRate, BigDecimal grossAmount, BigDecimal processingFee,
                          BigDecimal netProceeds, BigDecimal regularEmi, BigDecimal finalEmi, BigDecimal totalInterest,
                          BigDecimal totalInstallmentsPayable) {}

    public record Edit(String name, String description, Boolean active, BigDecimal minimumAmount, BigDecimal maximumAmount,
                       BigDecimal annualInterestRate, Integer minimumTenureMonths, Integer maximumTenureMonths,
                       BigDecimal processingFeeRate, BigDecimal earlyClosureFeeRate, Integer minimumAge,
                       Integer maximumAge, Integer minimumTrustScore, BigDecimal overdueFee) {
        public Edit {
            name = text(name, 120, false);
            description = text(description, 1000, true);
        }

        private static String text(String value, int maximum, boolean emptyAllowed) {
            if (value == null) {
                return null;
            }
            String trimmed = value.strip();
            if ((!emptyAllowed && trimmed.isEmpty()) || trimmed.length() > maximum
                    || trimmed.codePoints().anyMatch(Character::isISOControl)) {
                throw invalid();
            }
            return trimmed;
        }

        private LoanTerms terms(LoanTerms existing) {
            try {
                if (existing == null) {
                    return new LoanTerms(minimumAmount, maximumAmount, annualInterestRate, minimumTenureMonths,
                            maximumTenureMonths, value(processingFeeRate, BigDecimal.ZERO),
                            value(earlyClosureFeeRate, BigDecimal.ZERO), minimumAge, maximumAge, minimumTrustScore,
                            value(overdueFee, BigDecimal.ZERO));
                }
                return new LoanTerms(value(minimumAmount, existing.minimumAmount()), value(maximumAmount, existing.maximumAmount()),
                        value(annualInterestRate, existing.annualInterestRate()), value(minimumTenureMonths, existing.minimumTenureMonths()),
                        value(maximumTenureMonths, existing.maximumTenureMonths()), value(processingFeeRate, existing.processingFeeRate()),
                        value(earlyClosureFeeRate, existing.earlyClosureFeeRate()), value(minimumAge, existing.minimumAge()),
                        value(maximumAge, existing.maximumAge()), value(minimumTrustScore, existing.minimumTrustScore()),
                        value(overdueFee, existing.overdueFee()));
            } catch (IllegalArgumentException invalidTerms) {
                throw invalid();
            }
        }

        private RequestFingerprint.Builder fingerprint(String schema) {
            var builder = RequestFingerprint.builder(schema);
            field(builder, "name", name);
            field(builder, "description", description);
            field(builder, "active", active);
            field(builder, "minimumAmount", minimumAmount);
            field(builder, "maximumAmount", maximumAmount);
            field(builder, "annualInterestRate", annualInterestRate);
            field(builder, "minimumTenureMonths", minimumTenureMonths);
            field(builder, "maximumTenureMonths", maximumTenureMonths);
            field(builder, "processingFeeRate", processingFeeRate);
            field(builder, "earlyClosureFeeRate", earlyClosureFeeRate);
            field(builder, "minimumAge", minimumAge);
            field(builder, "maximumAge", maximumAge);
            field(builder, "minimumTrustScore", minimumTrustScore);
            field(builder, "overdueFee", overdueFee);
            return builder;
        }

        private static void field(RequestFingerprint.Builder builder, String name, Object value) {
            switch (value) {
                case String text -> builder.text(name, text);
                case Boolean flag -> builder.bool(name, flag);
                case Integer number -> builder.longValue(name, number);
                case BigDecimal decimal -> builder.decimal(name, decimal);
                case null -> builder.absent(name);
                default -> throw new IllegalArgumentException("Unsupported loan product field");
            }
        }
    }
}
