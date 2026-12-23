package com.apexbank.shared.email;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.net.ssl.SSLHandshakeException;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.testcontainers.images.builder.Transferable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@Testcontainers
class EmailDeliveryIntegrationTest {

    private static final String SENDER =
            "no-reply@apexbank.example";

    private static final String RECIPIENT =
            "customer@example.com";

    private static final String SUBJECT =
            "Apex Bank integration test";

    private static final String BODY =
            "This is a simulated banking email.\n"
                    + "No real recipient is contacted.";

    @Container
    static final GenericContainer<?> MAILPIT =
            new GenericContainer<>(
                    DockerImageName.parse(
                            "axllent/mailpit:v1.33.1"
                    )
            )
                    .withExposedPorts(1025, 8025)
                    .waitingFor(
                            Wait.forHttp("/readyz")
                                    .forPort(8025)
                                    .forStatusCode(200)
                    )
                    .withStartupTimeout(Duration.ofSeconds(60));

    @Test
    void submitsPlainTextEmailToMailpit() throws Exception {
        contextRunner(
                MAILPIT.getHost(),
                MAILPIT.getMappedPort(1025)
        ).run(context -> {
            assertThat(context).hasNotFailed();

            context.getBean(EmailSender.class)
                    .send(RECIPIENT, SUBJECT, BODY);
        });

        URI messageUri = new URI(
                "http",
                null,
                MAILPIT.getHost(),
                MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw",
                null,
                null
        );

        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {

            HttpResponse<byte[]> response = client.send(
                    HttpRequest.newBuilder(messageUri)
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray()
            );

            assertThat(response.statusCode()).isEqualTo(200);

            MimeMessage message = new MimeMessage(
                    Session.getInstance(new Properties()),
                    new ByteArrayInputStream(response.body())
            );

            assertThat(message.getFrom())
                    .hasSize(1);

            assertThat(message.getFrom()[0].toString())
                    .isEqualTo(SENDER);

            assertThat(message.getRecipients(
                    Message.RecipientType.TO
            )).hasSize(1);

            assertThat(message.getRecipients(
                    Message.RecipientType.TO
            )[0].toString()).isEqualTo(RECIPIENT);

            assertThat(message.getSubject())
                    .isEqualTo(SUBJECT);

            assertThat(message.isMimeType("text/plain"))
                    .isTrue();

            String receivedBody = ((String) message.getContent())
                    .replace("\r\n", "\n")
                    .stripTrailing();

            assertThat(receivedBody).isEqualTo(BODY);
        }
    }

    @Test
    void handlesUnavailableSmtpProvider() throws Exception {
        try (SocketChannel unavailableSmtp =
                     SocketChannel.open()) {

            unavailableSmtp.bind(
                    new InetSocketAddress("127.0.0.1", 0)
            );

            int port = ((InetSocketAddress)
                    unavailableSmtp.getLocalAddress()).getPort();

            contextRunner("127.0.0.1", port)
                    .run(context -> {
                        assertThat(context).hasNotFailed();

                        assertTimeoutPreemptively(
                                Duration.ofSeconds(10),
                                () -> assertDeliveryFailure(
                                        context.getBean(EmailSender.class)
                                )
                        );
                    });
        }
    }

    @Test
    void terminatesWhenSmtpServerDoesNotRespond()
            throws IOException {

        try (ServerSocket silentServer = new ServerSocket()) {

            silentServer.bind(
                    new InetSocketAddress("127.0.0.1", 0)
            );

            contextRunner(
                    "127.0.0.1",
                    silentServer.getLocalPort()
            ).run(context -> {
                assertThat(context).hasNotFailed();

                long startedAt = System.nanoTime();

                assertTimeoutPreemptively(
                        Duration.ofSeconds(12),
                        () -> assertDeliveryFailure(
                                context.getBean(EmailSender.class)
                        )
                );

                Duration elapsed = Duration.ofNanos(
                        System.nanoTime() - startedAt
                );

                assertThat(elapsed)
                        .isGreaterThanOrEqualTo(
                                Duration.ofSeconds(2)
                        )
                        .isLessThan(Duration.ofSeconds(12));
            });
        }
    }

    @Test
    void rejectsSmtpServerWithoutRequiredStartTls() {
        contextRunner(
                MAILPIT.getHost(),
                MAILPIT.getMappedPort(1025)
        )
                .withInitializer(context ->
                        context.getEnvironment()
                                .setActiveProfiles("prod"))
                .withPropertyValues(
                        "spring.mail.username=test-user",
                        "spring.mail.password=test-password",
                        "spring.mail.properties[mail.smtp.auth]=true",
                        "spring.mail.properties[mail.smtp.starttls.enable]=true",
                        "spring.mail.properties[mail.smtp.starttls.required]=true",
                        "spring.mail.properties[mail.smtp.ssl.checkserveridentity]=true"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertTimeoutPreemptively(
                            Duration.ofSeconds(10),
                            () -> assertDeliveryFailure(
                                    context.getBean(EmailSender.class)
                            )
                    );
                });
    }

    @Test
    void rejectsUntrustedSmtpCertificate(
            @TempDir Path tempDirectory
    ) throws Exception {

        Path keyStorePath =
                tempDirectory.resolve("smtp-test.p12");

        String password = "test-only-password";

        Process keytool = new ProcessBuilder(
                Path.of(
                        System.getProperty("java.home"),
                        "bin",
                        "keytool"
                ).toString(),
                "-genkeypair",
                "-alias", "smtp-test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-dname", "CN=localhost",
                "-ext", "SAN=DNS:localhost,IP:127.0.0.1",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", keyStorePath.toString(),
                "-storepass", password,
                "-keypass", password,
                "-noprompt"
        )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();

        try {
            assertThat(keytool.waitFor(30, TimeUnit.SECONDS))
                    .isTrue();

            assertThat(keytool.exitValue()).isZero();

        } finally {
            if (keytool.isAlive()) {
                keytool.destroyForcibly();
            }
        }

        KeyStore keyStore = KeyStore.getInstance("PKCS12");

        try (var input = Files.newInputStream(keyStorePath)) {
            keyStore.load(input, password.toCharArray());
        }

        String certificate = toPem(
                "CERTIFICATE",
                keyStore.getCertificate("smtp-test").getEncoded()
        );

        String privateKey = toPem(
                "PRIVATE KEY",
                keyStore.getKey(
                        "smtp-test",
                        password.toCharArray()
                ).getEncoded()
        );

        try (GenericContainer<?> tlsMailpit =
                     new GenericContainer<>(
                             DockerImageName.parse(
                                     "axllent/mailpit:v1.33.1"
                             )
                     )
                             .withExposedPorts(1025, 8025)
                             .withCopyToContainer(
                                     Transferable.of(certificate),
                                     "/tmp/smtp-cert.pem"
                             )
                             .withCopyToContainer(
                                     Transferable.of(privateKey),
                                     "/tmp/smtp-key.pem"
                             )
                             .withEnv(
                                     "MP_SMTP_TLS_CERT",
                                     "/tmp/smtp-cert.pem"
                             )
                             .withEnv(
                                     "MP_SMTP_TLS_KEY",
                                     "/tmp/smtp-key.pem"
                             )
                             .withEnv(
                                     "MP_SMTP_REQUIRE_STARTTLS",
                                     "true"
                             )
                             .withEnv(
                                     "MP_SMTP_AUTH_ACCEPT_ANY",
                                     "true"
                             )
                             .waitingFor(
                                     Wait.forHttp("/readyz")
                                             .forPort(8025)
                                             .forStatusCode(200)
                             )
                             .withStartupTimeout(
                                     Duration.ofSeconds(60)
                             )) {

            tlsMailpit.start();

            String host = tlsMailpit.getHost();
            int smtpPort = tlsMailpit.getMappedPort(1025);
            awaitSmtpGreeting(host, smtpPort);

            contextRunner(host, smtpPort)
                    .withInitializer(context ->
                            context.getEnvironment()
                                    .setActiveProfiles("prod"))
                    .withPropertyValues(
                            "spring.mail.username=test-user",
                            "spring.mail.password=test-password",
                            "spring.mail.properties[mail.smtp.auth]=true",
                            "spring.mail.properties[mail.smtp.starttls.enable]=true",
                            "spring.mail.properties[mail.smtp.starttls.required]=true",
                            "spring.mail.properties[mail.smtp.ssl.checkserveridentity]=true",
                            "spring.mail.properties[mail.smtp.timeout]=10000"
                    )
                    .run(context -> {
                        assertThat(context).hasNotFailed();

                        JavaMailSenderImpl sender =
                                context.getBean(JavaMailSenderImpl.class);

                        assertTimeoutPreemptively(
                                Duration.ofSeconds(15),
                                () -> assertThatThrownBy(
                                        sender::testConnection
                                ).hasCauseInstanceOf(SSLHandshakeException.class)
                        );

                        assertTimeoutPreemptively(
                                Duration.ofSeconds(15),
                                () -> assertDeliveryFailure(
                                        context.getBean(EmailSender.class)
                                )
                        );
                    });
        }
    }

    private static void awaitSmtpGreeting(String host, int port) {
        // HTTP readiness can precede a usable SMTP connection on the mapped port.
        await("Mailpit SMTP greeting")
                .atMost(Duration.ofSeconds(30))
                .ignoreException(IOException.class)
                .until(() -> {
                    try (var socket = new Socket()) {
                        socket.connect(new InetSocketAddress(host, port), 1000);
                        socket.setSoTimeout(1000);
                        var response = new BufferedReader(new InputStreamReader(
                                socket.getInputStream(), StandardCharsets.US_ASCII));
                        String greeting = response.readLine();
                        return greeting != null && greeting.startsWith("220 ");
                    }
                });
    }

    private static void assertDeliveryFailure(
            EmailSender emailSender
    ) {
        assertThatThrownBy(() -> emailSender.send(
                RECIPIENT, SUBJECT, BODY
        ))
                .isExactlyInstanceOf(EmailDeliveryException.class)
                .hasMessage("Email submission failed.")
                .hasNoCause();
    }

    private static ApplicationContextRunner contextRunner(
            String host,
            int port
    ) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        MailSenderAutoConfiguration.class
                ))
                .withUserConfiguration(EmailConfig.class)
                .withInitializer(context -> {
                    try {
                        YamlPropertySourceLoader loader =
                                new YamlPropertySourceLoader();

                        var sources = context.getEnvironment()
                                .getPropertySources();

                        sources.addLast(
                                loader.load(
                                        "email-test",
                                        new ClassPathResource(
                                                "application-test.yml"
                                        )
                                ).getFirst()
                        );

                        sources.addLast(
                                loader.load(
                                        "email-common",
                                        new ClassPathResource(
                                                "application.yml"
                                        )
                                ).getFirst()
                        );

                    } catch (IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                })
                .withPropertyValues(
                        "spring.mail.host=" + host,
                        "spring.mail.port=" + port
                );
    }

    private static String toPem(String type, byte[] encoded) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(
                64,
                new byte[]{'\n'}
        ).encodeToString(encoded)
                + "\n-----END " + type + "-----\n";
    }
}
