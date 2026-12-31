package com.apexbank.modules.notification.infrastructure.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

class NotificationPushTest {
    private static final String SCOPE = "arn:aws:lambda:ap-south-1:123456789012:function:";
    private static final String EMAIL = SCOPE + "emails:worker";
    private static final String TELEGRAM = SCOPE + "telegram:worker";
    private final Receipt receipt = new Receipt(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void exactChannelAliasesAndRuntimeRolesAreEnforced() {
        var env = new MockEnvironment()
                .withProperty("apexbank.production.enabled", "true")
                .withProperty("apexbank.wake.enabled", "true")
                .withProperty("apexbank.wake.function-arn", SCOPE + "wakes:worker")
                .withProperty("apexbank.wake.producers", "NOTIFICATION_PUBLICATION")
                .withProperty("apexbank.notification.push.enabled", "true")
                .withProperty("apexbank.notification.push.consumer-channel", "EMAIL")
                .withProperty("apexbank.notification.push.email-function-arn", EMAIL)
                .withProperty("apexbank.notification.push.telegram-function-arn", TELEGRAM)
                .withProperty("apexbank.notification.delivery-enabled", "true")
                .withProperty("apexbank.notification.telegram-delivery-enabled", "true");
        env.setActiveProfiles("prod");
        NotificationPushHandler.authorize(env, Channel.EMAIL, EMAIL);
        assertThatThrownBy(() -> NotificationPushHandler.authorize(env, Channel.EMAIL, TELEGRAM))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> NotificationPushHandler.authorize(env, Channel.TELEGRAM, TELEGRAM))
                .isInstanceOf(IllegalStateException.class);
        env.setProperty("apexbank.notification.push.telegram-function-arn", SCOPE + "emails:other");
        assertThatThrownBy(() -> NotificationPushHandler.authorize(env, Channel.EMAIL, EMAIL))
                .isInstanceOf(IllegalStateException.class);
        env.setProperty("apexbank.notification.push.telegram-function-arn", TELEGRAM);
        env.setProperty("apexbank.notification.aws.consumer-enabled", "true");
        assertThatThrownBy(() -> NotificationPushHandler.authorize(env, Channel.EMAIL, EMAIL))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void acceptedEmailAndUnconfirmedTelegramUseSeparateOpaqueReceipts() {
        var delivery = mock(NotificationDelivery.class);
        var lambda = mock(LambdaClient.class);
        var publisher = new NotificationPushConfiguration.Publisher(delivery, lambda,
                new NotificationPushConfiguration.Targets(EMAIL, TELEGRAM));
        when(delivery.reservePublication(any())).thenReturn(Optional.of(receipt));
        when(lambda.invoke(org.mockito.ArgumentMatchers.<Consumer<InvokeRequest.Builder>>any()))
                .thenAnswer(call -> {
                    var invoke = InvokeRequest.builder();
                    call.<Consumer<InvokeRequest.Builder>>getArgument(0).accept(invoke);
                    var request = invoke.build();
                    assertThat(request.invocationType()).isEqualTo(InvocationType.EVENT);
                    if (request.functionName().equals(EMAIL)) {
                        assertThat(DeliveryEnvelope.decode(request.payload().asByteArray(), Channel.EMAIL)).isEqualTo(receipt);
                        return InvokeResponse.builder().statusCode(202).build();
                    }
                    assertThat(request.functionName()).isEqualTo(TELEGRAM);
                    assertThat(DeliveryEnvelope.decode(request.payload().asByteArray(), Channel.TELEGRAM)).isEqualTo(receipt);
                    return InvokeResponse.builder().statusCode(200).build();
                });
        publisher.publish(Channel.EMAIL);
        publisher.publish(Channel.TELEGRAM);
        verify(delivery).completePublication(Channel.EMAIL, receipt, true);
        verify(delivery).completePublication(Channel.TELEGRAM, receipt, false);
    }

    @Test
    void decoderRejectsUnknownDuplicateTrailingCrossChannelAndOversizedEvents() {
        String payload = DeliveryEnvelope.encode(Channel.EMAIL, receipt);
        assertThat(DeliveryEnvelope.decode(payload.getBytes(StandardCharsets.UTF_8), Channel.EMAIL)).isEqualTo(receipt);
        assertThatThrownBy(() -> DeliveryEnvelope.decode(payload.getBytes(StandardCharsets.UTF_8), Channel.TELEGRAM))
                .isInstanceOf(IllegalArgumentException.class);
        for (String invalid : new String[]{payload + "{}", " ".repeat(257), "{\"unknown\":1," + payload.substring(1),
                "{\"version\":1," + payload.substring(1), payload.replace("\"version\":1", "\"version\":1.0")}) {
            assertThatThrownBy(() -> DeliveryEnvelope.decode(invalid.getBytes(StandardCharsets.UTF_8), Channel.EMAIL))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
