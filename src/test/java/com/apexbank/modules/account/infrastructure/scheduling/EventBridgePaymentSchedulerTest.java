package com.apexbank.modules.account.infrastructure.scheduling;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class EventBridgePaymentSchedulerTest {
    private static final UUID ID = UUID.fromString("b6a04847-53a4-4469-aec4-703188a2d66f");
    private static final String NAME = "payment-" + ID;
    private static final String GROUP = "apexbank-dev-scheduled-payments";
    private static final String FUNCTION = "arn:aws:lambda:ap-south-1:111122223333:function:scheduled-jobs";
    private static final String ROLE = "arn:aws:iam::111122223333:role/scheduler";
    private static final Instant ALIGNED = Instant.parse("2030-01-01T12:30:00Z");
    private final SchedulerClient client = mock(SchedulerClient.class);
    private final EventBridgePaymentScheduler scheduler = new EventBridgePaymentScheduler(client, GROUP, FUNCTION, ROLE);

    @Test
    void createsTheExactOneTimeScheduleWithAnOpaquePayload() {
        when(client.createSchedule(any(CreateScheduleRequest.class))).thenReturn(
                CreateScheduleResponse.builder().scheduleArn(
                        "arn:aws:scheduler:ap-south-1:111122223333:schedule/" + GROUP + "/" + NAME).build());
        scheduler.ensurePresent(ID, ALIGNED.plusNanos(1));

        var request = ArgumentCaptor.forClass(CreateScheduleRequest.class);
        verify(client).createSchedule(request.capture());
        var create = request.getValue();
        assertThat(create.name()).isEqualTo(NAME);
        assertThat(create.groupName()).isEqualTo(GROUP);
        assertThat(create.clientToken()).isEqualTo(ID.toString());
        assertThat(create.scheduleExpression()).isEqualTo("at(2030-01-01T12:31:00)");
        assertThat(create.scheduleExpressionTimezone()).isEqualTo("UTC");
        assertThat(create.flexibleTimeWindow().mode()).isEqualTo(FlexibleTimeWindowMode.OFF);
        assertThat(create.state()).isEqualTo(ScheduleState.ENABLED);
        assertThat(create.actionAfterCompletion()).isEqualTo(ActionAfterCompletion.DELETE);
        assertThat(create.target()).isEqualTo(target());
        verifyNoMoreInteractions(client);
        assertThat(EventBridgePaymentScheduler.scheduleExpression(ALIGNED)).isEqualTo("at(2030-01-01T12:30:00)");
    }

    @Test
    void missingScheduleConfirmationLeavesTheOutcomeRetryable() {
        when(client.createSchedule(any(CreateScheduleRequest.class)))
                .thenReturn(CreateScheduleResponse.builder().build());
        assertThatThrownBy(() -> scheduler.ensurePresent(ID, ALIGNED))
                .isInstanceOf(IllegalStateException.class).hasMessage("Unconfirmed payment schedule");
    }

    @Test
    void acceptsAMatchingScheduleOnConflictButRejectsAdditionalTargetSettings() {
        var get = GetScheduleRequest.builder().name(NAME).groupName(GROUP).build();
        when(client.createSchedule(any(CreateScheduleRequest.class))).thenThrow(ConflictException.builder().build());
        var existing = GetScheduleResponse.builder().name(NAME).groupName(GROUP)
                .scheduleExpression("at(2030-01-01T12:30:00)").scheduleExpressionTimezone("UTC")
                .flexibleTimeWindow(window -> window.mode(FlexibleTimeWindowMode.OFF))
                .state(ScheduleState.ENABLED).actionAfterCompletion(ActionAfterCompletion.DELETE);
        when(client.getSchedule(get)).thenReturn(existing.target(target()).build(),
                existing.target(target().toBuilder().deadLetterConfig(config -> config.arn("unexpected")).build()).build());

        assertThatCode(() -> scheduler.ensurePresent(ID, ALIGNED)).doesNotThrowAnyException();
        assertThatThrownBy(() -> scheduler.ensurePresent(ID, ALIGNED)).isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).getSchedule(get);
        verify(client, never()).updateSchedule(any(UpdateScheduleRequest.class));
    }

    @Test
    void propagatesAnAmbiguousCreateForDurableRetry() {
        var timeout = SdkClientException.create("test timeout");
        when(client.createSchedule(any(CreateScheduleRequest.class))).thenThrow(timeout);

        assertThatThrownBy(() -> scheduler.ensurePresent(ID, ALIGNED)).isSameAs(timeout);
        verify(client, never()).getSchedule(any(GetScheduleRequest.class));
    }

    @Test
    void treatsAbsentDeletionAsSuccessAndPropagatesOtherErrors() {
        var delete = DeleteScheduleRequest.builder().name(NAME).groupName(GROUP).build();
        var timeout = SdkClientException.create("test timeout");
        when(client.deleteSchedule(delete)).thenThrow(ResourceNotFoundException.builder().build()).thenThrow(timeout);

        scheduler.ensureAbsent(ID);
        assertThatThrownBy(() -> scheduler.ensureAbsent(ID)).isSameAs(timeout);
        verify(client, times(2)).deleteSchedule(delete);
    }

    private static Target target() {
        return Target.builder().arn(FUNCTION).roleArn(ROLE)
                .input("{\"type\":\"SCHEDULED_PAYMENT\",\"scheduledPaymentId\":\"" + ID + "\"}")
                .retryPolicy(policy -> policy.maximumEventAgeInSeconds(600).maximumRetryAttempts(3)).build();
    }
}
