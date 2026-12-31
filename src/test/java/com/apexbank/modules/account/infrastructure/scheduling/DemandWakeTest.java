package com.apexbank.modules.account.infrastructure.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.*;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

class DemandWakeTest {
    private static final String ARN = "arn:aws:lambda:ap-south-1:123456789012:function:wake:worker";
    private static final String DLQ = "arn:aws:sqs:ap-south-1:123456789012:wake-failure";
    private static final Instant SLOT = Instant.parse("2026-12-30T19:30:00Z");
    private final UUID id = UUID.randomUUID();
    private final SchedulerClient scheduler = mock(SchedulerClient.class);
    private final LambdaClient lambda = mock(LambdaClient.class);
    private final WakeTransport.Destination destination = new WakeTransport.Destination(ARN,
            "arn:aws:iam::123456789012:role/wakes", "work", DLQ);
    private final WakeTransport transport = new WakeTransport(scheduler, lambda, destination);

    @Test
    void onlyAuthoritativeOneAmIstDeadlineAndSelfDeletion() throws Exception {
        confirmCreate();
        transport.register(id, SLOT, SLOT.minusSeconds(3600));
        var capture = org.mockito.ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(scheduler).createSchedule(capture.capture());
        var request = capture.getValue();
        assertThat(request.scheduleExpression()).isEqualTo("at(2026-12-30T19:30:00)");
        assertThat(request.scheduleExpressionTimezone()).isEqualTo("UTC");
        assertThat(request.name()).isEqualTo("wake-" + id);
        assertThat(request.groupName()).isEqualTo(destination.group());
        assertThat(request.state()).isEqualTo(ScheduleState.ENABLED);
        assertThat(request.flexibleTimeWindow().mode()).isEqualTo(FlexibleTimeWindowMode.OFF);
        assertThat(request.actionAfterCompletion()).isEqualTo(ActionAfterCompletion.DELETE);
        assertThat(request.target().arn()).isEqualTo(ARN);
        assertThat(request.target().roleArn()).isEqualTo(destination.role());
        assertThat(request.target().deadLetterConfig().arn()).isEqualTo(DLQ);
        assertThat(request.target().retryPolicy().maximumEventAgeInSeconds()).isEqualTo(120);
        assertThat(request.target().retryPolicy().maximumRetryAttempts()).isEqualTo(1);
        assertThat(decode(request.target().input())).isEqualTo(id);
        assertThat(request.clientToken()).isEqualTo(id.toString());
        verifyNoMoreInteractions(scheduler, lambda);
    }

    @Test
    void nearDeadlineUsesFutureMinuteAndDueUsesAcceptedAsyncPush() throws Exception {
        confirmCreate();
        var invocation = InvokeRequest.builder();
        when(lambda.invoke(org.mockito.ArgumentMatchers.<java.util.function.Consumer<InvokeRequest.Builder>>any()))
                .thenAnswer(call -> {
                    call.<java.util.function.Consumer<InvokeRequest.Builder>>getArgument(0).accept(invocation);
                    return InvokeResponse.builder().statusCode(202).build();
                });
        transport.register(id, SLOT, SLOT.minusNanos(1));
        transport.register(id, SLOT, SLOT);
        var capture = org.mockito.ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(scheduler).createSchedule(capture.capture());
        assertThat(capture.getValue().scheduleExpression()).isEqualTo("at(2026-12-30T19:31:00)");
        var pushed = invocation.build();
        assertThat(pushed.functionName()).isEqualTo(ARN);
        assertThat(pushed.invocationType()).isEqualTo(InvocationType.EVENT);
        assertThat(decode(pushed.payload().asUtf8String())).isEqualTo(id);
    }

    @Test
    void rejectUnconfirmedAndConflictingRegistrations() {
        when(lambda.invoke(org.mockito.ArgumentMatchers.<java.util.function.Consumer<InvokeRequest.Builder>>any()))
                .thenReturn(InvokeResponse.builder().statusCode(200).build());
        assertThatThrownBy(() -> transport.register(id, SLOT, SLOT)).hasMessage("Unconfirmed asynchronous invocation");
        confirmCreate();
        transport.register(id, SLOT, SLOT.minusSeconds(300));
        var capture = org.mockito.ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(scheduler).createSchedule(capture.capture());
        var request = capture.getValue();
        var matching = GetScheduleResponse.builder().arn(destination.scheduleArn(request.name())).name(request.name())
                .groupName(request.groupName()).target(request.target()).scheduleExpression(request.scheduleExpression())
                .scheduleExpressionTimezone("UTC").flexibleTimeWindow(request.flexibleTimeWindow())
                .state(request.state()).actionAfterCompletion(request.actionAfterCompletion()).build();
        when(scheduler.createSchedule(any(CreateScheduleRequest.class))).thenThrow(ConflictException.builder().build());
        when(scheduler.getSchedule(org.mockito.ArgumentMatchers.<java.util.function.Consumer<GetScheduleRequest.Builder>>any()))
                .thenReturn(matching, matching.toBuilder().target(request.target().toBuilder().arn(ARN + "-other").build()).build());
        transport.register(id, SLOT, SLOT.minusSeconds(300));
        assertThatThrownBy(() -> transport.register(id, SLOT, SLOT.minusSeconds(300))).hasMessage("Conflicting wake schedule");
    }

    @Test
    void strictEventsAndRuntimeAliasAreCheckedWithoutInitializingSpring() throws Exception {
        var env = new MockEnvironment().withProperty("apexbank.wake.function-arn", ARN);
        env.setActiveProfiles("prod");
        assertThatThrownBy(() -> DemandWakeHandler.authorize(env, ARN)).isInstanceOf(IllegalStateException.class);
        env.setProperty("apexbank.production.enabled", "true");
        env.setProperty("apexbank.wake.enabled", "true");
        env.setProperty("apexbank.wake.consumer-enabled", "true");
        DemandWakeHandler.authorize(env, ARN);
        assertThatThrownBy(() -> DemandWakeHandler.authorize(env, ARN + "-other")).isInstanceOf(IllegalStateException.class);
        String event = "{\"version\":1,\"revision\":\"" + id + "\"}";
        assertThat(decode(event)).isEqualTo(id);
        for (var body : java.util.List.of(event + "{}", " ".repeat(129), event.replace("1,", "1.0,"),
                event.replace("1,", "2,"), event.replace("1,", "1,\"version\":1,"),
                event.replace("1,", "1,\"channel\":\"OTHER\","), "{\"Records\":[]}")) {
            assertThatThrownBy(() -> decode(body)).isInstanceOf(IllegalArgumentException.class);
        }
        env.setProperty("apexbank.production.http-enabled", "true");
        assertThatThrownBy(() -> DemandWakeHandler.authorize(env, ARN)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(scheduler, lambda);
    }

    private void confirmCreate() {
        when(scheduler.createSchedule(any(CreateScheduleRequest.class)))
                .thenReturn(CreateScheduleResponse.builder().scheduleArn(destination.scheduleArn("wake-" + id)).build());
    }

    @Test
    void shellEnvironmentUsesCanonicalNamesAndIndependentProducerExecutionAndRepairLists() {
        var variables = new java.util.HashMap<String, Object>();
        variables.put("APEXBANK_PRODUCTION_ENABLED", "true");
        variables.put("APEXBANK_PRODUCTION_JOBS", "ACCOUNT_EXPIRY");
        variables.put("APEXBANK_WAKE_ENABLED", "true");
        variables.put("APEXBANK_WAKE_CONSUMER_ENABLED", "true");
        variables.put("APEXBANK_WAKE_JOBS", "ACCOUNT_EXPIRY");
        variables.put("APEXBANK_WAKE_FUNCTION_ARN", ARN);
        variables.put("APEXBANK_WAKE_SCHEDULER_DLQ_ARN", DLQ);
        variables.put("APEXBANK_WAKE_ROLE_ARN", "arn:aws:iam::" + ARN.split(":")[4] + ":role/wake");
        variables.put("APEXBANK_WAKE_GROUP", "wake");
        var env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().replace("systemEnvironment",
                new org.springframework.core.env.SystemEnvironmentPropertySource("systemEnvironment", variables));
        env.setActiveProfiles("prod");
        DemandWakeHandler.authorize(env, ARN);
        assertThat(DemandWakeConfiguration.WakeSettings.load(env).producers()).isEmpty();
        assertThat(DemandWakeConfiguration.WakeSettings.load(env).jobs()).containsExactly(WakeJob.ACCOUNT_EXPIRY);

        variables.put("APEXBANK_PRODUCTION_JOBS", "DEBIT_CARD_EXPIRY");
        assertThatThrownBy(() -> DemandWakeConfiguration.WakeSettings.load(env)).hasMessageContaining("Unavailable wake family");
        variables.put("APEXBANK_WAKE_CONSUMER_ENABLED", "false");
        variables.put("APEXBANK_WAKE_REPAIR_ENABLED", "true");
        variables.put("APEXBANK_WAKE_REPAIR_JOBS", "ACCOUNT_EXPIRY");
        WakeRepairHandler.authorizeRuntime(env);
        assertThat(DemandWakeConfiguration.WakeSettings.load(env).repairJobs()).containsExactly(WakeJob.ACCOUNT_EXPIRY);
        variables.put("APEXBANK_WAKE_REPAIR_JOBS", "ACCOUNT_EXPIRY,ACCOUNT_EXPIRY");
        assertThatThrownBy(() -> DemandWakeConfiguration.WakeSettings.load(env)).hasMessageContaining("Invalid wake family list");
        variables.put("APEXBANK_WAKE_ENABLED", "yes");
        assertThatThrownBy(() -> DemandWakeConfiguration.WakeSettings.load(env)).hasMessage("Invalid wake activation flag");
    }

    @Test
    void recoveryEmailFamilyRequiresAtLeastOneEnabledWorker() {
        var env = new MockEnvironment();
        String customer = "apexbank.auth.recovery.worker-enabled";
        String employee = "apexbank.auth.employee-recovery.worker-enabled";
        env.setProperty(customer, "false");
        assertThat(WakeJob.RECOVERY_EMAIL.dependenciesEnabled(env)).isTrue();
        env.setProperty(employee, "false");
        assertThat(WakeJob.RECOVERY_EMAIL.dependenciesEnabled(env)).isFalse();
        env.setProperty(customer, "true");
        assertThat(WakeJob.RECOVERY_EMAIL.dependenciesEnabled(env)).isTrue();
    }

    @Test
    void repairRequiresOneExactFamilyAndExplicitBooleanApply() throws Exception {
        assertThat(repair("{\"family\":\"ACCOUNT_EXPIRY\"}").apply()).isFalse();
        assertThat(repair("{\"family\":\"ACCOUNT_EXPIRY\",\"apply\":true}").apply()).isTrue();
        for (String malformed : java.util.List.of(
                "{\"family\":\"account_expiry\"}",
                "{\"family\":\"ACCOUNT_EXPIRY\",\"apply\":\"true\"}",
                "{\"family\":\"ACCOUNT_EXPIRY\",\"apply\":false,\"apply\":true}",
                "{\"family\":\"ACCOUNT_EXPIRY\",\"destination\":\"elsewhere\"}",
                "{\"family\":\"ACCOUNT_EXPIRY\"}{}")) {
            assertThatThrownBy(() -> repair(malformed)).hasMessage("Invalid wake repair request");
        }
    }

    private static WakeRepairHandler.Request repair(String body) throws Exception {
        return WakeRepairHandler.decode(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private UUID decode(String body) throws Exception {
        return DemandWakeHandler.decode(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
