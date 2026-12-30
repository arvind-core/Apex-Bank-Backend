package com.apexbank.modules.customer.infrastructure.photo;

import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage.Unavailable;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class R2ProfilePhotoStorageTest {
    private static final byte[] CONTENT = {(byte) 255, (byte) 216, 1, 2, (byte) 255, (byte) 217};
    private static final R2ProfilePhotoProperties SYNTHETIC = new R2ProfilePhotoProperties(true, "a".repeat(32),
            "profile-photo-test", "b".repeat(32), "c".repeat(64));

    private final AtomicInteger response = new AtomicInteger(200);
    private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    private HttpServer server;
    private R2ProfilePhotoStorage storage;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.setExecutor(workers);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        headers.getFirst("Authorization"), headers.getFirst("Content-Type"),
                        headers.getFirst("Content-MD5"), headers.getFirst("Content-Encoding"),
                        headers.getFirst("Transfer-Encoding"), headers.getFirst("x-amz-checksum-mode"),
                        headers.getFirst("x-amz-sdk-checksum-algorithm"), headers.getFirst("If-None-Match"),
                        exchange.getRequestBody().readAllBytes()));
                int mode = response.get();
                if (mode == 0) {
                    Thread.sleep(8_000);
                    return;
                }
                if (mode == 404 || mode == 499) {
                    String code = mode == 404 ? "NoSuchKey" : "NoSuchBucket";
                    byte[] body = ("<Error><Code>" + code + "</Code></Error>")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/xml");
                    exchange.sendResponseHeaders(404, body.length);
                    exchange.getResponseBody().write(body);
                } else if ("GET".equals(exchange.getRequestMethod()) && mode >= 200 && mode < 300) {
                    exchange.getResponseHeaders().set("Content-Type", mode == 201 ? "image/png" : "image/jpeg");
                    if (mode == 206) {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write(new byte[CONTENT.length + 1]);
                    } else {
                        exchange.sendResponseHeaders(200, CONTENT.length);
                        exchange.getResponseBody().write(CONTENT);
                    }
                } else {
                    exchange.sendResponseHeaders(mode, -1);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        storage = R2ProfilePhotoStorage.connect(SYNTHETIC,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    @AfterEach
    void stop() {
        storage.close();
        server.stop(0);
        workers.shutdownNow();
    }

    @Test
    void sendsPathStyleSignedSinglePartOperationsWithDedicatedCredentialsAndChecksum() {
        UUID revision = UUID.randomUUID();
        storage.put(revision, CONTENT);
        assertThat(storage.get(revision, CONTENT.length)).hasValueSatisfying(bytes -> assertThat(bytes).isEqualTo(CONTENT));
        response.set(204);
        storage.delete(revision);
        assertThat(requests).extracting(Request::method).containsExactly("PUT", "GET", "DELETE");
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.path()).isEqualTo("/profile-photo-test/profile-photos/" + revision);
            assertThat(request.authorization()).contains("Credential=" + SYNTHETIC.accessKeyId() + "/")
                    .contains("/auto/s3/aws4_request").doesNotContain(SYNTHETIC.secretAccessKey());
            assertThat(request.checksumMode()).isNull();
            assertThat(request.sdkChecksum()).isNull();
        });
        var put = requests.element();
        assertThat(put.type()).isEqualTo("image/jpeg");
        assertThat(put.md5()).isNotBlank();
        assertThat(put.condition()).isEqualTo("*");
        assertThat(put.encoding()).isNull();
        assertThat(put.transferEncoding()).isNull();
        assertThat(put.body()).isEqualTo(CONTENT);
    }

    @Test
    void handlesMissingOversizedWrongTypeAndServerError() {
        UUID revision = UUID.randomUUID();
        response.set(404);
        assertThat(storage.get(revision, CONTENT.length)).isEmpty();
        storage.delete(revision);
        response.set(499);
        assertThatThrownBy(() -> storage.delete(revision)).isInstanceOf(Unavailable.class);
        for (int code : List.of(201, 206, 500)) {
            response.set(code);
            assertThatThrownBy(() -> storage.get(revision, CONTENT.length)).isInstanceOf(Unavailable.class)
                    .hasMessageNotContaining(SYNTHETIC.bucket());
        }
        assertThatThrownBy(() -> storage.get(revision, 2_097_153)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.put(revision, CONTENT)).isInstanceOf(Unavailable.class);
        assertThatThrownBy(() -> storage.delete(revision)).isInstanceOf(Unavailable.class);
    }

    @Test
    void timesOutWithinTheTotalBudget() {
        response.set(0);
        assertTimeout(Duration.ofSeconds(8), () -> assertThatThrownBy(() -> storage.get(UUID.randomUUID(), 6))
                .isInstanceOf(Unavailable.class));
        assertThat(requests.size()).isBetween(1, 2);
    }

    @Test
    void invalidDisabledAndTestConfigurationsNeverConstructAUsableClient() {
        var configuration = new R2ProfilePhotoConfiguration.Local();
        var invalid = new R2ProfilePhotoProperties(true, "https://untrusted.example", "test", "key", "secret");
        var disabled = new R2ProfilePhotoProperties(false, SYNTHETIC.accountId(), SYNTHETIC.bucket(),
                SYNTHETIC.accessKeyId(), SYNTHETIC.secretAccessKey());
        try (var missing = configuration.localProfilePhotoStorage(invalid);
             var off = configuration.localProfilePhotoStorage(disabled)) {
            assertThat(missing.destinationFingerprint()).isEmpty();
            assertThat(off.destinationFingerprint()).isEmpty();
            assertThatThrownBy(() -> missing.put(UUID.randomUUID(), CONTENT)).isInstanceOf(Unavailable.class);
        }
        new ApplicationContextRunner().withUserConfiguration(R2ProfilePhotoConfiguration.class)
                .withPropertyValues("spring.profiles.active=local,test,prod", "apexbank.customer.profile.r2.enabled=true")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(R2ProfilePhotoProperties.class)
                            .hasSingleBean(R2ProfilePhotoStorage.class);
                    assertThat(context.getBean(R2ProfilePhotoStorage.class).destinationFingerprint()).isEmpty();
                });
        new ApplicationContextRunner().withUserConfiguration(R2ProfilePhotoConfiguration.class)
                .withPropertyValues("spring.profiles.active=local", "apexbank.customer.profile.r2.enabled=invalid")
                .run(context -> assertThat(context.getBean(R2ProfilePhotoStorage.class).destinationFingerprint()).isEmpty());
        assertThat(invalid.toString()).doesNotContain("untrusted", "secret");
    }

    private record Request(String method, String path, String authorization, String type, String md5,
                           String encoding, String transferEncoding, String checksumMode, String sdkChecksum,
                           String condition, byte[] body) {
        @Override public String toString() { return "Request[REDACTED]"; }
    }

    @org.junit.jupiter.api.Test
    void productionDestinationRequiresExplicitActivationAndCompleteCredentials() {
        var runner = new ApplicationContextRunner().withUserConfiguration(R2ProfilePhotoConfiguration.class)
                .withPropertyValues("spring.profiles.active=prod", "apexbank.statement.storage-enabled=true",
                        "apexbank.customer.profile.r2.enabled=true", "apexbank.customer.profile.r2.account-id=" + "a".repeat(32),
                        "apexbank.customer.profile.r2.bucket=private-test",
                        "apexbank.customer.profile.r2.access-key-id=" + "b".repeat(32));
        runner.run(context -> assertThat(context.getBean(R2ProfilePhotoStorage.class).destinationFingerprint()).isEmpty());
        var active = runner.withPropertyValues("apexbank.production.enabled=true");
        active.run(context -> assertThat(context).hasFailed());
        var valid = active.withPropertyValues("apexbank.customer.profile.r2.secret-access-key=" + "c".repeat(64));
        valid.run(context -> assertThat(context.getBean(R2ProfilePhotoStorage.class).destinationFingerprint()).isPresent());
        valid.withPropertyValues("apexbank.customer.profile.r2.bucket=unsafe/path")
                .run(context -> assertThat(context).hasFailed());
        valid.withPropertyValues("spring.profiles.active=local,prod")
                .run(context -> assertThat(context.getBean(R2ProfilePhotoStorage.class).destinationFingerprint()).isEmpty());
    }
}
