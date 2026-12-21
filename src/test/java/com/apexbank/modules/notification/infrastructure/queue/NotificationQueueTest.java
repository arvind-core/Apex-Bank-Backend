package com.apexbank.modules.notification.infrastructure.queue;

import com.amazonaws.services.lambda.runtime.Context;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;
import software.amazon.awssdk.services.sns.model.PublishResponse;
import software.amazon.awssdk.services.sns.model.SnsException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NotificationQueueTest {
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:notification-email";
    private static final String OTHER = "arn:aws:sqs:us-east-1:000000000000:notification-telegram";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:notifications";
    private final Receipt receipt = new Receipt(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void snsUsesRawVersionedBodyAndAttributeAndOnlyRecordsPublication() {
        var delivery = mock(NotificationDelivery.class);
        var sns = mock(SnsClient.class);
        when(delivery.reservePublication(Channel.EMAIL)).thenReturn(Optional.of(receipt));
        when(sns.publish(any(PublishRequest.class))).thenReturn(PublishResponse.builder().messageId("synthetic-id").build());
        new SnsNotificationPublisher(delivery, sns, TOPIC).publish(Channel.EMAIL);
        var request = ArgumentCaptor.forClass(PublishRequest.class);
        verify(sns).publish(request.capture());
        assertThat(request.getValue().topicArn()).isEqualTo(TOPIC);
        assertThat(request.getValue().messageAttributes().get("channel").stringValue()).isEqualTo("EMAIL");
        assertThat(DeliveryEnvelope.decode(request.getValue().message(), Channel.EMAIL)).isEqualTo(receipt);
        verify(delivery).completePublication(Channel.EMAIL, receipt, true);
        verify(delivery, never()).acknowledgeQueued(any(), any());
    }

    @Test
    void actualSdkSignsAndMarshalsTheRawDeliveryIntoThePublishRequest() throws Exception {
        var delivery = mock(NotificationDelivery.class);
        var transport = mock(SdkHttpClient.class);
        var request = new java.util.concurrent.atomic.AtomicReference<HttpExecuteRequest>();
        var wireBody = new java.util.concurrent.atomic.AtomicReference<String>();
        when(transport.prepareRequest(any())).thenAnswer(invocation -> {
            HttpExecuteRequest wire = invocation.getArgument(0);
            request.set(wire);
            if (wire.contentStreamProvider().isPresent()) {
                try (var body = wire.contentStreamProvider().orElseThrow().newStream()) {
                    wireBody.set(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            return new software.amazon.awssdk.http.ExecutableHttpRequest() {
                @Override public HttpExecuteResponse call() {
                    var xml = """
                            <PublishResponse xmlns="http://sns.amazonaws.com/doc/2010-03-31/">
                              <PublishResult><MessageId>synthetic-id</MessageId></PublishResult>
                              <ResponseMetadata><RequestId>synthetic-request</RequestId></ResponseMetadata>
                            </PublishResponse>
                            """;
                    return HttpExecuteResponse.builder().response(SdkHttpResponse.builder().statusCode(200).build())
                            .responseBody(AbortableInputStream.create(new ByteArrayInputStream(
                                    xml.getBytes(StandardCharsets.UTF_8)))).build();
                }

                @Override public void abort() { }
            };
        });
        when(delivery.reservePublication(Channel.EMAIL)).thenReturn(Optional.of(receipt));
        try (var sdk = SnsClient.builder().region(Region.US_EAST_1).httpClient(transport)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        "synthetic-access", "synthetic-secret"))).build()) {
            new SnsNotificationPublisher(delivery, sdk, TOPIC).publish(Channel.EMAIL);
        }
        String wire = wireBody.get();
        if (wire == null || wire.isBlank()) {
            wire = request.get().httpRequest().getUri().getRawQuery();
        }
        assertThat(java.net.URLDecoder.decode(wire, StandardCharsets.UTF_8))
                .contains("Action=Publish", "Message=", "TopicArn=" + TOPIC, receipt.deliveryId().toString(),
                        receipt.leaseOwner().toString(), "EMAIL");
        verify(delivery).completePublication(Channel.EMAIL, receipt, true);
    }

    @Test
    void publicationFailureReturnsOwnershipToTheDatabaseRetrySchedule() {
        var delivery = mock(NotificationDelivery.class);
        var sns = mock(SnsClient.class);
        when(delivery.reservePublication(Channel.TELEGRAM)).thenReturn(Optional.of(receipt));
        when(sns.publish(any(PublishRequest.class))).thenThrow(SnsException.builder().message("synthetic").build());
        new SnsNotificationPublisher(delivery, sns, TOPIC).publish(Channel.TELEGRAM);
        verify(delivery).completePublication(Channel.TELEGRAM, receipt, false);
    }

    @Test
    void reportsOnlyPoisonUnavailableAndUnprocessedRecordsForRetry() throws Exception {
        var unavailable = new Receipt(UUID.randomUUID(), UUID.randomUUID());
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(60_000, 60_000, 60_000, 60_000, 60_000, 1);
        var handler = new EmailNotificationHandler(QUEUE, (channel, claim) ->
                channel == Channel.EMAIL && claim.equals(receipt));
        var response = handle(handler, context, List.of(
                record("accepted", QUEUE, DeliveryEnvelope.encode(Channel.EMAIL, receipt)),
                record("duplicate", QUEUE, DeliveryEnvelope.encode(Channel.EMAIL, receipt)),
                record("poison", QUEUE, "{\"version\":1,\"version\":1}"),
                record("wrong-queue", OTHER, DeliveryEnvelope.encode(Channel.EMAIL, receipt)),
                record("unavailable", QUEUE, DeliveryEnvelope.encode(Channel.EMAIL, unavailable)),
                record("time", QUEUE, DeliveryEnvelope.encode(Channel.EMAIL, receipt))));
        assertThat(response.path("batchItemFailures").valueStream().map(item -> item.path("itemIdentifier").asText()))
                .containsExactly("poison", "wrong-queue", "unavailable", "time");
    }

    @Test
    void separateTelegramEntryPointRejectsEmailEnvelope() throws Exception {
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenReturn(60_000);
        var handler = new TelegramNotificationHandler(OTHER, (channel, claim) ->
                channel == Channel.TELEGRAM && claim.equals(receipt));
        var response = handle(handler, context, List.of(
                record("telegram", OTHER, DeliveryEnvelope.encode(Channel.TELEGRAM, receipt)),
                record("email", OTHER, DeliveryEnvelope.encode(Channel.EMAIL, receipt))));
        assertThat(response.path("batchItemFailures").valueStream().map(item -> item.path("itemIdentifier").asText()))
                .containsExactly("email");
    }

    @Test
    void defaultAndMixedProdContextsDoNotInitializeAnSdkClient() {
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(SnsNotificationPublisher.Activation.class);
        runner.withPropertyValues("spring.profiles.active=test").run(context ->
                assertThat(context).doesNotHaveBean(SnsClient.class));
        runner.withPropertyValues("spring.profiles.active=local,prod",
                "apexbank.notification.aws.publisher-enabled=true").run(context ->
                assertThat(context).doesNotHaveBean(SnsClient.class));
    }

    private static tools.jackson.databind.JsonNode handle(SqsNotificationHandler handler, Context context,
            List<Map<String, String>> records) throws Exception {
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(DeliveryEnvelope.JSON.writeValueAsBytes(Map.of("Records", records))),
                output, context);
        return DeliveryEnvelope.JSON.readTree(output.toByteArray());
    }

    private static Map<String, String> record(String id, String queue, String body) {
        return Map.of("messageId", id, "eventSourceARN", queue, "eventSource", "aws:sqs", "body", body);
    }
}
