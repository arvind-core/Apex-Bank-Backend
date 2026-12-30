package com.apexbank.modules.statement.infrastructure.storage;

import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementObject.Destination;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;

public final class StatementS3Fixture implements StatementStorage, AutoCloseable {
    public static final Destination DESTINATION = new Destination("a".repeat(32), "statement-fixture");
    private final HttpServer server;
    private final R2StatementStorage storage;
    private final ConcurrentHashMap<String, Stored> objects = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
    public volatile boolean losePutAcknowledgment;
    public volatile boolean failGet;
    public volatile boolean failDelete;
    public volatile boolean partial;
    public volatile boolean wrongBinding;
    public volatile boolean wrongArtifact;
    public volatile boolean corruptPut;
    public volatile BiConsumer<StatementObject, byte[]> beforePut = (_, _) -> {};
    public volatile Runnable afterGet = () -> {};

    public StatementS3Fixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", this::handle);
        server.start();
        storage = R2StatementStorage.connect(DESTINATION, URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "b".repeat(32), "c".repeat(64));
    }

    @Override
    public Optional<Destination> destination() {
        return storage.destination();
    }

    @Override
    public void put(StatementObject object, byte[] contents) {
        requireNoTransaction();
        beforePut.accept(object, contents);
        storage.put(object, contents);
    }

    @Override
    public Optional<byte[]> get(StatementObject object) {
        requireNoTransaction();
        var result = storage.get(object);
        afterGet.run();
        return result;
    }

    @Override
    public void delete(StatementObject object) {
        requireNoTransaction();
        storage.delete(object);
    }

    private static void requireNoTransaction() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new AssertionError("Statement storage called within a database transaction");
        }
    }

    public java.util.List<String> calls() {
        return java.util.List.copyOf(calls);
    }

    public void remove(String key) {
        objects.remove("/" + DESTINATION.bucket() + "/" + key);
    }

    public void alterByte(String key, int offset) {
        objects.compute("/" + DESTINATION.bucket() + "/" + key, (_, stored) -> {
            byte[] changed = stored.bytes().clone();
            changed[offset] ^= 1;
            return new Stored(changed, stored.mediaType(), stored.request(), stored.artifact());
        });
    }

    public void replaceBytes(String key, byte[] contents) {
        objects.compute("/" + DESTINATION.bucket() + "/" + key, (_, stored) ->
                new Stored(contents.clone(), stored.mediaType(), stored.request(), stored.artifact()));
    }

    public void seedProfilePhoto(String key, byte[] contents) {
        if (!key.startsWith("profile-photos/")) {
            throw new IllegalArgumentException("Expected a profile-photo key");
        }
        objects.put("/" + DESTINATION.bucket() + "/" + key, new Stored(contents.clone(), "image/png", "", ""));
    }

    public boolean contains(String key) {
        return objects.containsKey("/" + DESTINATION.bucket() + "/" + key);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            calls.add(method + " " + path);
            var headers = exchange.getRequestHeaders();
            switch (method) {
                case "PUT" -> {
                    byte[] contents = exchange.getRequestBody().readAllBytes();
                    if (corruptPut) {
                        contents[contents.length / 2] ^= 1;
                    }
                    var stored = new Stored(contents, headers.getFirst("Content-Type"),
                            headers.getFirst("x-amz-meta-apex-statement"), headers.getFirst("x-amz-meta-apex-artifact"));
                    if (!"*".equals(headers.getFirst("If-None-Match")) || objects.putIfAbsent(path, stored) != null) {
                        error(exchange, 412, "PreconditionFailed");
                    } else if (losePutAcknowledgment) {
                        error(exchange, 500, "InternalError");
                    } else {
                        exchange.sendResponseHeaders(200, -1);
                    }
                }
                case "GET" -> {
                    var stored = objects.get(path);
                    if (failGet) {
                        error(exchange, 503, "SlowDown");
                    } else if (stored == null) {
                        error(exchange, 404, "NoSuchKey");
                    } else {
                        var response = exchange.getResponseHeaders();
                        response.set("Content-Type", stored.mediaType());
                        response.set("x-amz-meta-apex-statement", wrongBinding ? "other" : stored.request());
                        response.set("x-amz-meta-apex-artifact", wrongArtifact ? "other" : stored.artifact());
                        exchange.sendResponseHeaders(200, stored.bytes().length);
                        exchange.getResponseBody().write(stored.bytes(), 0,
                                stored.bytes().length - (partial ? 1 : 0));
                    }
                }
                case "DELETE" -> {
                    if (failDelete) {
                        error(exchange, 503, "SlowDown");
                    } else if (objects.remove(path) == null) {
                        error(exchange, 404, "NoSuchKey");
                    } else {
                        exchange.sendResponseHeaders(204, -1);
                    }
                }
                default -> error(exchange, 405, "MethodNotAllowed");
            }
        }
    }

    private static void error(HttpExchange exchange, int status, String code) throws IOException {
        var body = ("<Error><Code>" + code + "</Code></Error>").getBytes(StandardCharsets.US_ASCII);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    @Override
    public void close() {
        storage.close();
        server.stop(0);
    }

    private record Stored(byte[] bytes, String mediaType, String request, String artifact) {}
}
