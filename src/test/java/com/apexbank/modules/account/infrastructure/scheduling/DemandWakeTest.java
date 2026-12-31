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
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

class DemandWakeTest {
    private static final String ARN = "arn:aws:sqs:ap-south-1:123456789012:worker";
    private static final Instant SLOT = Instant.parse("2026-12-30T19:30:00Z");
    private final UUID id = UUID.randomUUID();
    private final SchedulerClient scheduler = mock(SchedulerClient.class);
    private final SqsClient queue = mock(SqsClient.class);
    private final WakeTransport transport = new WakeTransport(scheduler, queue, ARN,
            "arn:aws:iam::123456789012:role/wakes", "work", ARN + "-dead");

    @Test
    void onlyAuthoritativeOneAmIstDeadlineAndSelfDeletion() {
        when(scheduler.createSchedule(any(CreateScheduleRequest.class)))
                .thenReturn(CreateScheduleResponse.builder().scheduleArn("synthetic").build());
        transport.register(id, SLOT, SLOT.minusSeconds(3600));
        var capture = org.mockito.ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(scheduler).createSchedule(capture.capture());
        var request = capture.getValue();
        assertThat(request.scheduleExpression()).isEqualTo("at(2026-12-30T19:30:00)");
        assertThat(request.flexibleTimeWindow().mode()).isEqualTo(FlexibleTimeWindowMode.OFF);
        assertThat(request.actionAfterCompletion()).isEqualTo(ActionAfterCompletion.DELETE);
        assertThat(request.target().arn()).isEqualTo(ARN);
        assertThat(request.target().input()).isEqualTo(id.toString());
        assertThat(request.clientToken()).isEqualTo(id.toString());
        verifyNoMoreInteractions(scheduler, queue);
    }

    @Test
    void nearDeadlineRoundsUpAndImmediateWorkUsesNoDelay() {
        when(queue.sendMessage(any(SendMessageRequest.class))).thenReturn(SendMessageResponse.builder().messageId("ok").build());
        transport.register(id, SLOT, SLOT.minusNanos(1));
        transport.register(id, SLOT, SLOT.plusSeconds(90));
        var capture = org.mockito.ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(queue, times(2)).sendMessage(capture.capture());
        assertThat(capture.getAllValues()).extracting(SendMessageRequest::delaySeconds).containsExactly(1, 0);
        verifyNoInteractions(scheduler);
    }

    @Test
    void rejectUnconfirmedAndConflictingRegistrations() {
        when(queue.sendMessage(any(SendMessageRequest.class))).thenReturn(SendMessageResponse.builder().build());
        assertThatThrownBy(() -> transport.register(id, SLOT, SLOT)).isInstanceOf(IllegalStateException.class);
        when(scheduler.createSchedule(any(CreateScheduleRequest.class))).thenThrow(ConflictException.builder().build());
        when(scheduler.getSchedule(org.mockito.ArgumentMatchers.<java.util.function.Consumer<GetScheduleRequest.Builder>>any()))
                .thenReturn(GetScheduleResponse.builder().name("other").build());
        assertThatThrownBy(() -> transport.register(id, SLOT, SLOT.minusSeconds(300))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noCallerSelectedJobTargetPreparationOrNotificationQueue() throws Exception {
        var env = new MockEnvironment().withProperty("apexbank.wake.queue-arn", ARN);
        env.setActiveProfiles("prod");
        assertThatThrownBy(() -> DemandWakeHandler.authorizedQueue(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("apexbank.production.enabled", "true");
        env.setProperty("apexbank.wake.enabled", "true");
        env.setProperty("apexbank.wake.consumer-enabled", "true");
        assertThat(DemandWakeHandler.authorizedQueue(env)).isEqualTo(ARN);
        assertThat(decode(ARN, id.toString())).isEqualTo(id);
        assertThatThrownBy(() -> decode(ARN + "other", id.toString())).isInstanceOf(IllegalArgumentException.class);
        for (var body : new String[]{"PREPARE", "STATEMENT_GENERATION", "target", "PREPARE"}) {
            assertThatThrownBy(() -> decode(ARN, body)).isInstanceOf(IllegalArgumentException.class);
        }
        env.setProperty("apexbank.production.http-enabled", "true");
        assertThatThrownBy(() -> DemandWakeHandler.authorizedQueue(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("apexbank.production.http-enabled", "false");
        env.setProperty("apexbank.notification.aws.telegram-queue-arn", ARN);
        assertThatThrownBy(() -> DemandWakeHandler.authorizedQueue(env)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(scheduler, queue);
    }

    @Test
    void shellEnvironmentUsesCanonicalNamesAndIndependentProducerExecutionAndRepairLists() {
        var variables = new java.util.HashMap<String, Object>();
        variables.put("APEXBANK_PRODUCTION_ENABLED", "true");
        variables.put("APEXBANK_PRODUCTION_JOBS", "ACCOUNT_EXPIRY");
        variables.put("APEXBANK_WAKE_ENABLED", "true");
        variables.put("APEXBANK_WAKE_CONSUMER_ENABLED", "true");
        variables.put("APEXBANK_WAKE_JOBS", "ACCOUNT_EXPIRY");
        variables.put("APEXBANK_WAKE_QUEUE_ARN", ARN);
        variables.put("APEXBANK_WAKE_REDRIVE_DLQ_ARN", ARN + "-redrive");
        variables.put("APEXBANK_WAKE_SCHEDULER_DLQ_ARN", ARN + "-scheduler");
        variables.put("APEXBANK_WAKE_ROLE_ARN", "arn:aws:iam::" + ARN.split(":")[4] + ":role/wake");
        variables.put("APEXBANK_WAKE_GROUP", "wake");
        var env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().replace("systemEnvironment",
                new org.springframework.core.env.SystemEnvironmentPropertySource("systemEnvironment", variables));
        env.setActiveProfiles("prod");
        assertThat(DemandWakeHandler.authorizedQueue(env)).isEqualTo(ARN);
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

    private UUID decode(String arn, String body) throws Exception {
        String json = """
                {"Records":[{"eventSource":"aws:sqs","eventSourceARN":"%s","body":"%s"}]}
                """.formatted(arn, body);
        return DemandWakeHandler.decode(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), ARN);
    }
}
