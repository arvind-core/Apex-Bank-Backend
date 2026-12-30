package com.apexbank.modules.statement.infrastructure.storage;

import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementObject.Destination;
import com.apexbank.modules.statement.domain.StatementReport;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;

final class R2StatementStorage implements StatementStorage, AutoCloseable {
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PDF_END = "%%EOF".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CSV_MAGIC = "\"Apex Bank Account Statement\"".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CSV_END = "\r\n".getBytes(StandardCharsets.US_ASCII);

    private final S3Client client;
    private final Destination destination;

    R2StatementStorage(S3Client client, Destination destination) {
        this.client = client;
        this.destination = destination;
    }

    static R2StatementStorage connect(Destination destination, URI endpoint, String access, String secret) {
        var client = S3Client.builder().endpointOverride(endpoint).region(Region.of("auto"))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(1))
                        .socketTimeout(Duration.ofSeconds(2)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(config -> config.apiCallAttemptTimeout(TIMEOUT).apiCallTimeout(TIMEOUT)
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
                .build();
        return new R2StatementStorage(client, destination);
    }

    @Override
    public Optional<Destination> destination() {
        return Optional.ofNullable(destination);
    }

    @Override
    public void put(StatementObject object, byte[] contents) {
        validate(object);
        checkContents(object, contents);
        try {
            client.putObject(request -> request.bucket(destination.bucket()).key(object.key())
                            .ifNoneMatch("*").contentType(object.mediaType()).cacheControl("private, no-store")
                            .metadata(metadata(object)), RequestBody.fromBytes(contents));
        } catch (SdkException failure) {
            // The persisted intent remains available for recovery, including an uncertain PUT acknowledgment.
            throw new Unavailable();
        }
    }

    @Override
    public Optional<byte[]> get(StatementObject object) {
        if (object.checksum() == null || object.size() < 1 || object.size() > StatementReport.MAX_BYTES) {
            throw new IntegrityFailure();
        }
        validate(object);
        long started = System.nanoTime();
        Optional<byte[]> downloaded;
        try {
            downloaded = client.getObject(request -> request.bucket(destination.bucket()).key(object.key()),
                    (response, stream) -> {
                        if (!object.mediaType().equals(response.contentType())
                                || !Long.valueOf(object.size()).equals(response.contentLength())
                                || !response.metadata().entrySet().containsAll(metadata(object).entrySet())) {
                            stream.abort();
                            return Optional.<byte[]>empty();
                        }
                        byte[] data = new byte[object.size()];
                        try {
                            int offset = 0;
                            while (offset < data.length) {
                                int count = stream.read(data, offset, Math.min(data.length - offset, 8192));
                                if (count <= 0 || System.nanoTime() - started >= TIMEOUT.toNanos()) {
                                    throw new Unavailable();
                                }
                                offset += count;
                            }
                            if (stream.read() >= 0) {
                                stream.abort();
                                return Optional.<byte[]>empty();
                            }
                            if (System.nanoTime() - started >= TIMEOUT.toNanos()) {
                                throw new Unavailable();
                            }
                            return Optional.of(data);
                        } catch (IOException | RuntimeException failure) {
                            stream.abort();
                            throw new Unavailable();
                        }
                    });
        } catch (S3Exception failure) {
            if (missing(failure)) {
                return Optional.empty();
            }
            throw new Unavailable();
        } catch (SdkException failure) {
            throw new Unavailable();
        }
        byte[] contents = downloaded.orElseThrow(IntegrityFailure::new);
        checkContents(object, contents);
        return downloaded;
    }

    @Override
    public void delete(StatementObject object) {
        validate(object);
        try {
            client.deleteObject(request -> request.bucket(destination.bucket()).key(object.key()));
        } catch (S3Exception failure) {
            if (!missing(failure)) {
                throw new Unavailable();
            }
        } catch (SdkException failure) {
            throw new Unavailable();
        }
    }

    private static boolean missing(S3Exception failure) {
        return failure.statusCode() == 404 && failure.awsErrorDetails() != null
                && "NoSuchKey".equals(failure.awsErrorDetails().errorCode());
    }

    private void validate(StatementObject object) {
        if (client == null || object.id() == null || object.requestId() == null || object.format() == null
                || !destination.equals(object.destination()) || !object.expectedKey().equals(object.key())) {
            throw new Unavailable();
        }
    }

    private static Map<String, String> metadata(StatementObject object) {
        return Map.of("apex-statement", object.requestId().toString(), "apex-artifact", object.id().toString());
    }

    private static void checkContents(StatementObject object, byte[] contents) {
        if (contents.length != object.size() || contents.length > StatementReport.MAX_BYTES) {
            throw new IntegrityFailure();
        }
        boolean pdf = object.format() == Format.PDF;
        byte[] prefix = pdf ? PDF_MAGIC : CSV_MAGIC;
        byte[] suffix = pdf ? PDF_END : CSV_END;
        int end = contents.length;
        if (pdf) {
            while (end > 0 && (contents[end - 1] == '\n' || contents[end - 1] == '\r')) {
                end--;
            }
        }
        if (end < prefix.length + suffix.length
                || !Arrays.equals(contents, 0, prefix.length, prefix, 0, prefix.length)
                || !Arrays.equals(contents, end - suffix.length, end, suffix, 0, suffix.length)
                || object.checksum() == null || !object.checksum().matches(contents)) {
            throw new IntegrityFailure();
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
    }
}
