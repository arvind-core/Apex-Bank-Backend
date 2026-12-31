package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import com.apexbank.shared.scheduling.Production;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.ApexBankBackendApplication;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferExecution;
import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.modules.account.application.scheduled.ExecuteScheduledPayment;
import com.apexbank.modules.account.application.scheduled.LoanOriginationRecoveryRequested;
import com.apexbank.modules.account.application.scheduled.LoanCollectionRequested;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentRecovery;
import com.apexbank.modules.organization.application.decommission.BranchDecommissionExecution;
import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import com.apexbank.shared.scheduling.RequestCleanupRequested;
import com.apexbank.shared.scheduling.StatementJobRequested;
import com.apexbank.shared.scheduling.StatementJobRequested.Kind;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import com.apexbank.shared.scheduling.LambdaPush;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

public final class ScheduledJobsHandler implements RequestStreamHandler {
    private static final int MAX_EVENT_BYTES = 1024;
    private static final int MIN_PAYMENT_REMAINING_MILLIS = 45_000;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final TypeReference<Map<String, Object>> EVENT = new TypeReference<>() {};

    private final Consumer<IntSupplier> recovery;
    private final Consumer<IntSupplier> creditCards;
    private final Consumer<IntSupplier> loanRecovery;
    private final Consumer<IntSupplier> loanCollections;
    private final BiConsumer<Instant, IntSupplier> branchTransfers;
    private final BiConsumer<Instant, IntSupplier> branchDecommission;

    private final BiConsumer<UUID, Context> execution;

    private ConfigurableApplicationContext applicationContext;


    public ScheduledJobsHandler() {
        this.execution = this::executeInSpring;
        this.recovery = this::recoverInSpring;
        this.creditCards = remaining -> applicationContext("CREDIT_CARD_MAINTENANCE").publishEvent(new CreditCardMaintenanceRequested(remaining));
        this.loanRecovery = remaining -> dispatchLoanRecovery(applicationContext("LOAN_ORIGINATION_RECOVERY"), remaining);
        this.loanCollections = remaining -> applicationContext("LOAN_COLLECTION").publishEvent(new LoanCollectionRequested(remaining));
        this.branchTransfers = (slot, remaining) -> applicationContext("BRANCH_TRANSFER_EXECUTION").getBean(BranchTransferExecution.class).process(slot, remaining);
        this.branchDecommission = (slot, remaining) -> applicationContext("BRANCH_DECOMMISSION_EXECUTION").getBean(BranchDecommissionExecution.class)
                .process(slot, remaining);
    }

    ScheduledJobsHandler(Consumer<UUID> execution) {
        this(execution, remaining -> {
            throw new IllegalStateException(
                    "Recovery is not configured"
            );
        });
    }

    ScheduledJobsHandler(
            Consumer<UUID> execution,
            Consumer<IntSupplier> recovery
    ) {
        this(execution, recovery, remaining -> {
            throw new IllegalStateException("Credit card maintenance is not configured");
        });
    }

    ScheduledJobsHandler(Consumer<UUID> execution, Consumer<IntSupplier> recovery, Consumer<IntSupplier> creditCards) {
        this(execution, recovery, creditCards, remaining -> {
            throw new IllegalStateException("Loan recovery is not configured");
        });
    }

    ScheduledJobsHandler(Consumer<UUID> execution, Consumer<IntSupplier> recovery, Consumer<IntSupplier> creditCards,
                         Consumer<IntSupplier> loanRecovery) {
        this(execution, recovery, creditCards, loanRecovery, remaining -> {
            throw new IllegalStateException("Loan collection is not configured");
        });
    }

    ScheduledJobsHandler(Consumer<UUID> execution, Consumer<IntSupplier> recovery, Consumer<IntSupplier> creditCards,
                         Consumer<IntSupplier> loanRecovery, Consumer<IntSupplier> loanCollections) {
        this(execution, recovery, creditCards, loanRecovery, loanCollections, (slot, remaining) -> {
            throw new IllegalStateException("Branch transfer execution is not configured");
        });
    }

    ScheduledJobsHandler(Consumer<UUID> execution, Consumer<IntSupplier> recovery, Consumer<IntSupplier> creditCards,
                         Consumer<IntSupplier> loanRecovery, Consumer<IntSupplier> loanCollections,
                         BiConsumer<Instant, IntSupplier> branchTransfers) {
        this(execution, recovery, creditCards, loanRecovery, loanCollections, branchTransfers, (slot, remaining) -> {
            throw new IllegalStateException("Branch decommissioning is not configured");
        });
    }

    ScheduledJobsHandler(Consumer<UUID> execution, Consumer<IntSupplier> recovery, Consumer<IntSupplier> creditCards,
                         Consumer<IntSupplier> loanRecovery, Consumer<IntSupplier> loanCollections,
                         BiConsumer<Instant, IntSupplier> branchTransfers, BiConsumer<Instant, IntSupplier> branchDecommission) {
        Objects.requireNonNull(execution);
        this.branchDecommission = Objects.requireNonNull(branchDecommission);
        this.branchTransfers = Objects.requireNonNull(branchTransfers);
        this.loanCollections = Objects.requireNonNull(loanCollections);
        this.loanRecovery = Objects.requireNonNull(loanRecovery);
        this.creditCards = Objects.requireNonNull(creditCards);
        this.execution = (id, context) -> execution.accept(id);
        this.recovery = Objects.requireNonNull(recovery);
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        byte[] payload = input.readNBytes(MAX_EVENT_BYTES + 1);
        if (payload.length > MAX_EVENT_BYTES) {
            throw new IllegalArgumentException("Invalid scheduled job event size");
        }
        Map<String, Object> event;
        try {
            event = JSON.readValue(payload, EVENT);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IllegalArgumentException("Invalid scheduled job JSON");
        }
        var entrypoint = new StandardEnvironment();
        if (entrypoint.matchesProfiles("prod")) {
            authorizePaymentAlias(entrypoint, event, context);
        }
        handleRequest(event, context);
        output.write(new byte[] {'n', 'u', 'l', 'l'});
    }

    static void authorizePaymentAlias(Environment env, Map<String, Object> event, Context context) {
        if (event == null || !"SCHEDULED_PAYMENT".equals(event.get("type")) || context == null
                || !Production.job(env, "SCHEDULED_PAYMENT")
                || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false)
                || !LambdaPush.requireAlias(env.getProperty("apexbank.scheduling.aws.lambda-arn",
                        env.getProperty("AWS_SCHEDULED_JOBS_LAMBDA_ARN", ""))).equals(context.getInvokedFunctionArn())) {
            throw new IllegalStateException("Production direct invocation requires the scheduled payment alias");
        }
    }

    void handleRequest(
            Map<String, Object> event,
            Context context
    ) {
        if (event != null && "AUTHENTICATION_CLEANUP".equals(event.get("type"))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid scheduled authentication cleanup event");
            }
            if (context.getRemainingTimeInMillis() >= AuthenticationCleanupRequested.MIN_REMAINING_MILLIS) {
                var application = applicationContext("AUTHENTICATION_CLEANUP");
                if (context.getRemainingTimeInMillis() >= AuthenticationCleanupRequested.MIN_REMAINING_MILLIS) {
                    application.publishEvent(new AuthenticationCleanupRequested(context::getRemainingTimeInMillis));
                }
            }
            return;
        }

        if (event != null && "REQUEST_CLEANUP".equals(event.get("type"))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid scheduled request cleanup event");
            }
            if (context.getRemainingTimeInMillis() >= RequestCleanupRequested.MIN_REMAINING_MILLIS) {
                var application = applicationContext("REQUEST_CLEANUP");
                if (context.getRemainingTimeInMillis() >= RequestCleanupRequested.MIN_REMAINING_MILLIS) {
                    application.publishEvent(new RequestCleanupRequested(context::getRemainingTimeInMillis));
                }
            }
            return;
        }

        if (event != null && ("STATEMENT_GENERATION".equals(event.get("type"))
                || "STATEMENT_MAINTENANCE".equals(event.get("type")))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid scheduled statement event");
            }
            if (context.getRemainingTimeInMillis() >= 6_000) {
                Kind kind = "STATEMENT_GENERATION".equals(event.get("type")) ? Kind.GENERATION : Kind.MAINTENANCE;
                var application = applicationContext((String) event.get("type"));
                if (context.getRemainingTimeInMillis() >= 6_000) {
                    application.publishEvent(new StatementJobRequested(kind, context::getRemainingTimeInMillis));
                }
            }
            return;
        }

        if (event != null && ("BRANCH_TRANSFER_EXECUTION".equals(event.get("type"))
                || "BRANCH_DECOMMISSION_EXECUTION".equals(event.get("type")))) {
            if (event.size() != 2 || context == null || !(event.get("plannedSlot") instanceof String value)) {
                throw new IllegalArgumentException("Invalid scheduled branch operation");
            }
            Instant slot;
            try {
                slot = Instant.parse(value);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("Invalid scheduled branch operation slot");
            }
            var job = "BRANCH_DECOMMISSION_EXECUTION".equals(event.get("type")) ? branchDecommission : branchTransfers;
            job.accept(slot, context::getRemainingTimeInMillis);
            return;
        }

        if (event != null && "LOAN_COLLECTION".equals(event.get("type"))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid loan collection event");
            }
            loanCollections.accept(context::getRemainingTimeInMillis);
            return;
        }

        if (event != null && "LOAN_ORIGINATION_RECOVERY".equals(event.get("type"))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid loan origination recovery event");
            }
            loanRecovery.accept(context::getRemainingTimeInMillis);
            return;
        }

        if (event != null && "CREDIT_CARD_MAINTENANCE".equals(event.get("type"))) {
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid credit card maintenance event");
            }
            creditCards.accept(context::getRemainingTimeInMillis);
            return;
        }

        if (event != null
                && "SCHEDULED_PAYMENT_RECOVERY"
                .equals(event.get("type"))) {

            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException(
                        "Invalid scheduled payment recovery event"
                );
            }

            recovery.accept(context::getRemainingTimeInMillis);

            return;
        }

        if (event != null && event.get("type") instanceof String type && !"SCHEDULED_PAYMENT".equals(type)) {
            MaintenanceRequested.Kind kind;
            try {
                kind = MaintenanceRequested.Kind.valueOf(type);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid scheduled payment event");
            }
            if (event.size() != 1 || context == null) {
                throw new IllegalArgumentException("Invalid maintenance event");
            }
            var request = new MaintenanceRequested(kind, context::getRemainingTimeInMillis);
            if (request.canStart()) {
                var application = applicationContext(type);
                if (kind.enabled(application.getEnvironment()) && request.canStart()) {
                    application.publishEvent(request);
                }
            }
            return;
        }

        UUID paymentId = validateEvent(event);

        requirePaymentTime(context);
        execution.accept(paymentId, context);

    }

    private static void requirePaymentTime(Context context) {
        if (context != null && context.getRemainingTimeInMillis() <= MIN_PAYMENT_REMAINING_MILLIS) {
            throw new IllegalStateException("Insufficient time to execute scheduled payment");
        }
    }

    private void executeInSpring(UUID paymentId, Context context) {
        if (context == null) {
            throw new IllegalArgumentException("Missing payment invocation context");
        }
        var application = applicationContext("SCHEDULED_PAYMENT");
        requirePaymentTime(context);
        application.getBean(ExecuteScheduledPayment.class).execute(paymentId);
    }

    private ConfigurableApplicationContext applicationContext(String type) {
        var application = nonWebContext();
        var environment = application.getEnvironment();
        if (environment.matchesProfiles("prod") && !Production.job(environment, type)) {
            throw new IllegalStateException("LOAN_ORIGINATION_RECOVERY".equals(type)
                    ? "Loan origination recovery is not active" : "Production job is not active");
        }
        return application;
    }

    void handleWake(Map<String, Object> event, Context context) {
        if ("BRANCH_TRANSFER_EXECUTION".equals(event.get("type"))) {
            var slot = Instant.parse((String) event.get("plannedSlot"));
            applicationContext("BRANCH_TRANSFER_EXECUTION").getBean(BranchTransferExecution.class)
                    .processWake(slot, context::getRemainingTimeInMillis);
            return;
        }
        handleRequest(event, context);
    }

    synchronized ConfigurableApplicationContext nonWebContext() {
        if (applicationContext == null) {
            applicationContext = nonWebApplication().run();
        }

        return applicationContext;
    }

    static SpringApplicationBuilder nonWebApplication() {
        return new SpringApplicationBuilder(ApexBankBackendApplication.class)
                .web(WebApplicationType.NONE)
                .properties(Map.of(
                        "spring.datasource.hikari.data-source-properties[connectTimeout]", "10",
                        "spring.datasource.hikari.data-source-properties[socketTimeout]", "15"));
    }

    private static UUID validateEvent(Map<String, Object> event) {
        if (event == null
                || event.size() != 2
                || !"SCHEDULED_PAYMENT".equals(event.get("type"))
                || !(event.get("scheduledPaymentId") instanceof String value)) {

            throw new IllegalArgumentException(
                    "Invalid scheduled payment event"
            );
        }

        UUID paymentId;

        try {
            paymentId = UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "Invalid scheduled payment identifier"
            );
        }

        if (!paymentId.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(
                    "Invalid scheduled payment identifier"
            );
        }

        return paymentId;
    }

    private void recoverInSpring(IntSupplier remainingMillis) {
        applicationContext("SCHEDULED_PAYMENT_RECOVERY")
                .getBean(ScheduledPaymentRecovery.class)
                .recover(remainingMillis);
    }

    private static void dispatchLoanRecovery(ApplicationContext application, IntSupplier remainingMillis) {
        if (!application.getEnvironment().matchesProfiles(LoanOriginationRecoveryRequested.WORKER_PROFILE)) {
            throw new IllegalStateException("Loan origination recovery is not active");
        }
        application.publishEvent(new LoanOriginationRecoveryRequested(remainingMillis));
    }
}
