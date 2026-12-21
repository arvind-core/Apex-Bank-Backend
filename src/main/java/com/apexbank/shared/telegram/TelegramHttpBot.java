package com.apexbank.shared.telegram;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class TelegramHttpBot implements TelegramBot, AutoCloseable {
    private static final String API = "https://api.telegram.org/bot";
    private static final int MAX_RESPONSE = 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final HttpClient client;
    private final String username;
    private final String token;

    TelegramHttpBot(HttpClient client, String username, String token) {
        if (username == null || !username.matches("[A-Za-z0-9_]{5,32}") || token == null
                || !token.matches("[0-9]{5,20}:[A-Za-z0-9_-]{20,80}")) {
            throw new IllegalStateException("Telegram bot configuration is missing or invalid");
        }
        this.client = client;
        this.username = username;
        this.token = token;
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    @Override
    public String username() {
        return username;
    }

    @Override
    public List<Update> getUpdates(Long offset, Duration timeout) {
        if (offset != null && offset <= 0) {
            throw new Unavailable();
        }
        Map<String, Object> fields = new HashMap<>(Map.of("limit", 100, "timeout", 0));
        if (offset != null) {
            fields.put("offset", offset);
        }
        var reply = call("getUpdates", fields, timeout);
        if (reply == null || !reply.accepted() || !reply.body().path("result").isArray()
                || reply.body().path("result").size() > 100) {
            throw new Unavailable();
        }
        List<Update> updates = new ArrayList<>();
        for (var node : reply.body().path("result")) {
            var id = node.path("update_id");
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) {
                throw new Unavailable();
            }
            updates.add(update(id.asLong(), node.path("message")));
        }
        return List.copyOf(updates);
    }

    private Update update(long id, JsonNode message) {
        var chat = message.path("chat");
        var sender = message.path("from");
        var chatId = chat.path("id");
        var senderId = sender.path("id");
        var text = message.path("text");
        if (!"private".equals(chat.path("type").asText()) || !chatId.isIntegralNumber() || !chatId.canConvertToLong()
                || chatId.asLong() <= 0 || !senderId.isIntegralNumber() || !senderId.canConvertToLong()
                || senderId.asLong() != chatId.asLong() || !sender.path("is_bot").isBoolean() || sender.path("is_bot").asBoolean()
                || message.has("forward_origin") || message.has("forward_from") || message.has("forward_from_chat")
                || message.has("forward_sender_name") || message.has("forward_date") || message.has("is_automatic_forward")
                || message.has("via_bot") || message.has("sender_chat") || !text.isString()) {
            return new Update(id, null, null);
        }
        String value = text.asText();
        String prefix = "/start ";
        if (!value.startsWith(prefix)) {
            return new Update(id, null, null);
        }
        return new Update(id, value.substring(prefix.length()), chatId.asLong());
    }

    @Override
    public SendResult sendMessage(long chatId, String text) {
        var reply = call("sendMessage", Map.of("chat_id", chatId, "text", text), Duration.ofSeconds(5));
        if (reply == null) {
            return new SendResult(SendStatus.UNKNOWN, 0);
        }
        if (reply.accepted() && reply.body().path("result").path("message_id").isIntegralNumber()) {
            return new SendResult(SendStatus.ACCEPTED, 0);
        }
        long code = reply.status() >= 400 ? reply.status() : reply.body().path("error_code").asLong();
        if (code == 429) {
            var retry = reply.body().path("parameters").path("retry_after");
            return new SendResult(SendStatus.THROTTLED, retry.isIntegralNumber() && retry.canConvertToLong()
                    ? Math.clamp(retry.asLong(), 1, 31_536_000) : 30);
        }
        if (code == 400 || code == 403) {
            return new SendResult(SendStatus.REJECTED, 0);
        }
        return new SendResult(code >= 500 ? SendStatus.UNAVAILABLE : SendStatus.UNKNOWN, 0);
    }

    private Reply call(String method, Map<String, Object> payload, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            return null;
        }
        try {
            var request = HttpRequest.newBuilder(URI.create(API + token + "/" + method))
                    .header("Content-Type", "application/json").timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(payload))).build();
            var exchange = client.sendAsync(request, ignored -> new BoundedBody());
            try {
                var response = exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
                return new Reply(response.statusCode(), responseJson(response.body()));
            } finally {
                if (!exchange.isDone()) {
                    exchange.cancel(true);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            // The HTTP request URI and provider errors may contain secrets.
            return null;
        }
    }

    private static JsonNode responseJson(byte[] bytes) {
        try {
            var body = JSON.readTree(bytes);
            return body == null ? JSON.createObjectNode() : body;
        } catch (tools.jackson.core.JacksonException malformed) {
            return JSON.createObjectNode();
        }
    }

    private record Reply(int status, JsonNode body) {
        boolean accepted() {
            return status >= 200 && status < 300 && body.path("ok").isBoolean() && body.path("ok").asBoolean();
        }

        @Override public String toString() { return "TelegramReply[REDACTED]"; }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = MAX_RESPONSE;

        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    delegate.onError(new IllegalStateException("Telegram response exceeded the transport limit"));
                    return;
                }
            }
            delegate.onNext(buffers);
        }

        @Override public void onError(Throwable failure) { delegate.onError(failure); }

        @Override public void onComplete() { delegate.onComplete(); }
    }
}
