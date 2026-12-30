package com.apexbank.modules.account.infrastructure.scheduling;

import com.amazonaws.services.lambda.runtime.Context;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import com.apexbank.shared.scheduling.RequestCleanupRequested;
import com.apexbank.shared.scheduling.StatementJobRequested;
import com.apexbank.shared.scheduling.StatementJobRequested.Kind;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScheduledJobsHandlerTest {

    private final ArrayList<UUID> executed = new ArrayList<>();

    private final ScheduledJobsHandler handler =
            new ScheduledJobsHandler(executed::add);

    @Test
    void delegatesValidPaymentEvent() {
        UUID id = UUID.randomUUID();

        handler.handleRequest(Map.of(
                "type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", id.toString()
        ), null);

        assertThat(executed).containsExactly(id);
    }

    @Test
    void acceptsTheActualWireEventAndRejectsDuplicateKeysAndTrailingJson() throws Exception {
        var id = UUID.randomUUID();
        var output = new ByteArrayOutputStream();
        var event = "{\"type\":\"SCHEDULED_PAYMENT\",\"scheduledPaymentId\":\"" + id + "\"}";
        handler.handleRequest(stream(event), output, null);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThatThrownBy(() -> handler.handleRequest(stream(event + "{}"), output, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(stream(event.replaceFirst("\\{", "{\"type\":\"SCHEDULED_PAYMENT\",")),
                output, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(stream(" ".repeat(1025)), output, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).containsExactly(id);
    }

    @Test
    void statementEventsDispatchOnlyStrictBudgetedScans() throws Exception {
        var received = new ArrayList<Kind>();
        try (var application = new AnnotationConfigApplicationContext()) {
            application.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof StatementJobRequested requested) {
                    received.add(requested.kind());
                }
            });
            application.refresh();
            var handler = new ScheduledJobsHandler();
            ReflectionTestUtils.setField(handler, "applicationContext", application);
            var context = mock(Context.class);
            var output = new ByteArrayOutputStream();
            String generation = "{\"type\":\"STATEMENT_GENERATION\"}";
            String maintenance = "{\"type\":\"STATEMENT_MAINTENANCE\"}";
            when(context.getRemainingTimeInMillis()).thenReturn(100, 90_000, 90_000);
            handler.handleRequest(stream(generation), output, context);
            assertThat(received).isEmpty();
            handler.handleRequest(stream(generation), output, context);
            handler.handleRequest(stream(maintenance), output, context);
            assertThat(received).containsExactly(Kind.GENERATION, Kind.MAINTENANCE);
            assertThatThrownBy(() -> handler.handleRequest(stream(generation), output, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> handler.handleRequest(stream(generation + "{}"), output, context))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> handler.handleRequest(stream(
                    "{\"type\":\"STATEMENT_MAINTENANCE\",\"requestId\":\"foreign\"}"), output, context))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static ByteArrayInputStream stream(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void authenticationCleanupAcceptsOnlyATypedBudgetedTick() throws Exception {
        String request = "{\"type\":\"AUTHENTICATION_CLEANUP\"}";
        var received = new ArrayList<AuthenticationCleanupRequested>();
        try (var application = new AnnotationConfigApplicationContext()) {
            application.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof AuthenticationCleanupRequested cleanup) {
                    received.add(cleanup);
                }
            });
            application.refresh();
            var handler = new ScheduledJobsHandler();
            var context = mock(Context.class);
            when(context.getRemainingTimeInMillis()).thenReturn(14_999);
            var low = new ByteArrayOutputStream();
            handler.handleRequest(stream(request), low, context);
            assertThat(low.toString(StandardCharsets.UTF_8)).isEqualTo("null");
            assertThat(ReflectionTestUtils.getField(handler, "applicationContext")).isNull();
            ReflectionTestUtils.setField(handler, "applicationContext", application);
            when(context.getRemainingTimeInMillis()).thenReturn(15_000, 14_999);
            handler.handleRequest(stream(request), new ByteArrayOutputStream(), context);
            assertThat(received).isEmpty();
            when(context.getRemainingTimeInMillis()).thenReturn(16_500, 15_000, 13_000);
            var success = new ByteArrayOutputStream();
            handler.handleRequest(stream(request), success, context);
            assertThat(success.toString(StandardCharsets.UTF_8)).isEqualTo("null");
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().remainingMillis().getAsInt()).isEqualTo(13_000);
            assertThatThrownBy(() -> handler.handleRequest(stream(request), new ByteArrayOutputStream(), null))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String invalid : java.util.List.of(request + "{}", "{\"type\":\"AUTHENTICATION_CLEANUP\",\"type\":\"AUTHENTICATION_CLEANUP\"}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"cutoff\":null}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"batchSize\":100}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"target\":\"otp\"}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"id\":1}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"plannedSlot\":\"2026-12-01\"}",
                    "{\"type\":\"AUTHENTICATION_CLEANUP\",\"unknown\":true}",
                    "{\"type\":\"AUTH_CLEANUP\"}", request + " ".repeat(1024), "[", "null")) {
                assertThatThrownBy(() -> handler.handleRequest(stream(invalid), new ByteArrayOutputStream(), context))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(received).hasSize(1);
        }
    }

    @Test
    void requestCleanupAcceptsOnlyTheExactEventAndKeepsTheBudgetLive() throws Exception {
        String request = "{\"type\":\"REQUEST_CLEANUP\"}";
        var worker = new ScheduledJobsHandler();
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(30_000);
        for (String invalid : List.of(request + "{}", request.replace("}", ",\"type\":\"REQUEST_CLEANUP\"}"),
                request + " ".repeat(1024), "{", "null", "{\"type\":null}", "{\"type\":\"request_cleanup\"}")) {
            assertThatThrownBy(() -> worker.handleRequest(stream(invalid), new ByteArrayOutputStream(), context))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String extra : List.of("id", "target", "batchSize", "timestamp", "plannedSlot", "cutoff")) {
            String invalid = request.replace("}", ",\"" + extra + "\":null}");
            assertThatThrownBy(() -> worker.handleRequest(stream(invalid), new ByteArrayOutputStream(), context))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> worker.handleRequest(stream(request), new ByteArrayOutputStream(), null))
                .isInstanceOf(IllegalArgumentException.class);
        when(context.getRemainingTimeInMillis()).thenReturn(19_999);
        var response = new ByteArrayOutputStream();
        worker.handleRequest(stream(request), response, context);
        assertThat(response.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(ReflectionTestUtils.getField(worker, "applicationContext")).isNull();
        var received = new ArrayList<Integer>();
        try (var application = new AnnotationConfigApplicationContext()) {
            application.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof RequestCleanupRequested cleanup) {
                    received.add(cleanup.remainingMillis().getAsInt());
                }
            });
            application.refresh();
            ReflectionTestUtils.setField(worker, "applicationContext", application);
            when(context.getRemainingTimeInMillis()).thenReturn(25_000, 19_999);
            worker.handleRequest(stream(request), new ByteArrayOutputStream(), context);
            assertThat(received).isEmpty();
            when(context.getRemainingTimeInMillis()).thenReturn(25_000, 20_000, 19_000);
            response.reset();
            worker.handleRequest(stream(request + " ".repeat(1024 - request.length())), response, context);
            assertThat(response.toString(StandardCharsets.UTF_8)).isEqualTo("null");
            assertThat(received).containsExactly(19_000);
        }
    }

    @Test
    void rejectsUnknownEventType() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of(
                "type", "UNKNOWN",
                "scheduledPaymentId", UUID.randomUUID().toString()
        ), null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(executed).isEmpty();
    }

    @Test
    void rejectsInvalidPaymentIdentifier() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of(
                "type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", "invalid-uuid"
        ), null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(executed).isEmpty();
    }

    @Test
    void rejectsNonCanonicalUuidAndMissingEvent() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", "1-1-1-1-1"), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void dispatchesRecoveryWithTheLiveRemainingTimeAndRejectsMalformedRecovery() {
        var budget = new ArrayList<Integer>();
        var recovery = new ScheduledJobsHandler(executed::add, remaining -> budget.add(remaining.getAsInt()));
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(150_000, 110_000);
        var event = Map.<String, Object>of("type", "SCHEDULED_PAYMENT_RECOVERY");

        recovery.handleRequest(event, context);
        recovery.handleRequest(event, context);

        assertThat(budget).containsExactly(150_000, 110_000);
        assertThatThrownBy(() -> recovery.handleRequest(event, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> recovery.handleRequest(Map.of("type", "SCHEDULED_PAYMENT_RECOVERY",
                "scheduledPaymentId", UUID.randomUUID().toString()), context)).isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void delegatesCreditCardMaintenanceWithoutAcceptingResourceIds() throws Exception {
        var calls = new ArrayList<Integer>();
        var handler = new ScheduledJobsHandler(executed::add, ignored -> {}, remaining -> calls.add(remaining.getAsInt()));
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(120_000);
        var body = "{\"type\":\"CREDIT_CARD_MAINTENANCE\"}";
        var output = new ByteArrayOutputStream();

        handler.handleRequest(stream(body), output, context);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(calls).containsExactly(120_000);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "CREDIT_CARD_MAINTENANCE", "cardId", UUID.randomUUID()), context))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "CREDIT_CARD_MAINTENANCE"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void delegatesLoanOriginationRecoveryWithTheLiveBudget() throws Exception {
        var calls = new ArrayList<Integer>();
        var handler = new ScheduledJobsHandler(executed::add, ignored -> {}, ignored -> {},
                remaining -> calls.add(remaining.getAsInt()));
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(80_000);
        var output = new ByteArrayOutputStream();
        handler.handleRequest(stream("{\"type\":\"LOAN_ORIGINATION_RECOVERY\"}"), output, context);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(calls).containsExactly(80_000);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "LOAN_ORIGINATION_RECOVERY", "id", "extra"), context))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void rejectsProductionLoanRecoveryEvenWhenLocalProfileIsAlsoActive() {
        try (var application = new AnnotationConfigApplicationContext()) {
            application.getEnvironment().setActiveProfiles("prod", "local");
            application.refresh();
            var handler = new ScheduledJobsHandler();
            ReflectionTestUtils.setField(handler, "applicationContext", application);
            var context = mock(Context.class);
            var output = new ByteArrayOutputStream();

            assertThatThrownBy(() -> handler.handleRequest(stream("{\"type\":\"LOAN_ORIGINATION_RECOVERY\"}"), output, context))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Loan origination recovery is not active");
            assertThat(output.size()).isZero();
        }
    }

    @Test
    void dispatchesBranchTransfersForOnlyTheExplicitPlannedSlot() throws Exception {
        var calls = new ArrayList<Instant>();
        var handler = new ScheduledJobsHandler(executed::add, ignored -> {}, ignored -> {}, ignored -> {}, ignored -> {},
                (slot, budget) -> {
                    assertThat(budget.getAsInt()).isEqualTo(52_000);
                    calls.add(slot);
                });
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(52_000);
        var slot = Instant.parse("2028-01-01T20:30:00Z");
        var output = new ByteArrayOutputStream();
        handler.handleRequest(stream("""
                {"type":"BRANCH_TRANSFER_EXECUTION","plannedSlot":"2028-01-01T20:30:00Z"}
                """), output, context);
        assertThat(calls).containsExactly(slot);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "BRANCH_TRANSFER_EXECUTION",
                "plannedSlot", slot.toString(), "force", true), context)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "BRANCH_TRANSFER_EXECUTION",
                "plannedSlot", "invalid"), context)).isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void dispatchesOnlyTheScheduledDecommissionSlotAndPassesTheLiveBudget() throws Exception {
        var calls = new ArrayList<Instant>();
        var handler = new ScheduledJobsHandler(executed::add, ignored -> {}, ignored -> {}, ignored -> {}, ignored -> {},
                (slot, remaining) -> { throw new AssertionError("Wrong branch job"); }, (slot, remaining) -> {
                    assertThat(remaining.getAsInt()).isEqualTo(50_000);
                    calls.add(slot);
                });
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(50_000);
        var slot = Instant.parse("2028-01-01T20:30:00Z");
        var output = new ByteArrayOutputStream();
        handler.handleRequest(stream("""
                {"type":"BRANCH_DECOMMISSION_EXECUTION","plannedSlot":"2028-01-01T20:30:00Z"}
                """), output, context);
        assertThat(calls).containsExactly(slot);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "BRANCH_DECOMMISSION_EXECUTION",
                "plannedSlot", slot.toString(), "branchId", "override"), context)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void delegatesLoanCollectionWithTheLiveBudgetAndRejectsOverrides() throws Exception {
        var calls = new ArrayList<Integer>();
        var handler = new ScheduledJobsHandler(executed::add, ignored -> {}, ignored -> {}, ignored -> {},
                remaining -> calls.add(remaining.getAsInt()));
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(85_000);
        var output = new ByteArrayOutputStream();
        handler.handleRequest(stream("{\"type\":\"LOAN_COLLECTION\"}"), output, context);
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(calls).containsExactly(85_000);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "LOAN_COLLECTION", "date", "2028-01-01"), context))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "LOAN_COLLECTION"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void refusesToBeginAnIndividualExecutionNearLambdaTimeout() {
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(45_000);
        assertThatThrownBy(() -> handler.handleRequest(Map.of("type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", UUID.randomUUID().toString()), context)).isInstanceOf(IllegalStateException.class);
        assertThat(executed).isEmpty();
    }

    @Test
    void rejectsMissingPaymentIdentifier() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of(
                "type", "SCHEDULED_PAYMENT"
        ), null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(executed).isEmpty();
    }

    @Test
    void rejectsUnexpectedFields() {
        assertThatThrownBy(() -> handler.handleRequest(Map.of(
                "type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", UUID.randomUUID().toString(),
                "amount", 500
        ), null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(executed).isEmpty();
    }

    @Test
    void propagatesExecutionFailure() {
        var failingHandler = new ScheduledJobsHandler(id -> {
            throw new IllegalStateException("Execution unavailable");
        });

        assertThatThrownBy(() -> failingHandler.handleRequest(Map.of(
                "type", "SCHEDULED_PAYMENT",
                "scheduledPaymentId", UUID.randomUUID().toString()
        ), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Execution unavailable");
    }

    @Test
    void productionMaintenanceRequiresAllowlistFeatureAndLiveBudget() {
        try (var app = new AnnotationConfigApplicationContext()) {
            app.getEnvironment().setActiveProfiles("prod");
            var flags = new org.springframework.mock.env.MockPropertySource()
                    .withProperty("apexbank.production.enabled", "true")
                    .withProperty("apexbank.production.jobs", "PROFILE_PHOTO_CLEANUP");
            app.getEnvironment().getPropertySources().addFirst(flags);
            var calls = new ArrayList<MaintenanceRequested>();
            app.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof MaintenanceRequested request) {
                    calls.add(request);
                }
            });
            app.refresh();
            var worker = new ScheduledJobsHandler();
            ReflectionTestUtils.setField(worker, "applicationContext", app);
            var context = mock(Context.class);
            when(context.getRemainingTimeInMillis()).thenReturn(60_000);
            Map<String, Object> event = Map.of("type", "PROFILE_PHOTO_CLEANUP");
            worker.handleRequest(event, context);
            assertThat(calls).isEmpty();
            flags.setProperty("apexbank.customer.profile.photo-cleanup-enabled", "true");
            when(context.getRemainingTimeInMillis()).thenReturn(60_000, 44_999);
            worker.handleRequest(event, context);
            assertThat(calls).isEmpty();
            when(context.getRemainingTimeInMillis()).thenReturn(60_000);
            worker.handleRequest(event, context);
            assertThat(calls).hasSize(1);
            when(context.getRemainingTimeInMillis()).thenReturn(1);
            assertThat(calls.getFirst().canStart()).isFalse();
            when(context.getRemainingTimeInMillis()).thenReturn(60_000);
            assertThatThrownBy(() -> worker.handleRequest(Map.of("type", "ACCOUNT_EXPIRY"), context))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> worker.handleRequest(Map.of("type", "ACCOUNT_EXPIRY", "force", true), context))
                    .isInstanceOf(IllegalArgumentException.class);
            app.getEnvironment().addActiveProfile("test");
            assertThatThrownBy(() -> worker.handleRequest(event, context)).isInstanceOf(IllegalStateException.class);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(MaintenanceRequested.Kind.class)
    void dispatchesOnlyTheSelectedProductionMaintenanceKind(MaintenanceRequested.Kind kind) {
        try (var app = new AnnotationConfigApplicationContext()) {
            app.getEnvironment().setActiveProfiles("prod");
            var flags = new org.springframework.mock.env.MockPropertySource()
                    .withProperty("apexbank.production.jobs", kind.name())
                    .withProperty("apexbank.customer.profile.photo-cleanup-enabled", "true")
                    .withProperty("apexbank.audit.export-worker-enabled", "true")
                    .withProperty("apexbank.account.request-cleanup-enabled", "false")
                    .withProperty("apexbank.notification.reconciliation-enabled", "true")
                    .withProperty("apexbank.notification.cleanup-enabled", "true")
                    .withProperty("apexbank.notification.aws.publisher-enabled", "true")
                    .withProperty("apexbank.notification.telegram-delivery-enabled", "true")
                    .withProperty("apexbank.production.enabled", "false");
            app.getEnvironment().getPropertySources().addFirst(flags);
            var calls = new ArrayList<MaintenanceRequested.Kind>();
            app.addApplicationListener(event -> {
                if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof MaintenanceRequested request) {
                    calls.add(request.kind());
                }
            });
            app.refresh();
            var worker = new ScheduledJobsHandler();
            ReflectionTestUtils.setField(worker, "applicationContext", app);
            var context = mock(Context.class);
            when(context.getRemainingTimeInMillis()).thenReturn(90_000);
            Map<String, Object> event = Map.of("type", kind.name());
            assertThatThrownBy(() -> worker.handleRequest(event, context)).isInstanceOf(IllegalStateException.class);
            flags.setProperty("apexbank.production.enabled", "true");
            worker.handleRequest(event, context);
            assertThat(calls).containsExactly(kind);
        }
    }
}
