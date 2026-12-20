package com.apexbank.modules.customer.infrastructure.photo;

import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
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

final class R2ProfilePhotoStorage implements ProfilePhotoStorage, AutoCloseable {
    private static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(6);
    private final S3Client client;
    private final String bucket;
    private final String destination;

    R2ProfilePhotoStorage(S3Client client, String bucket, String destination) {
        this.client = client;
        this.bucket = bucket;
        this.destination = destination;
    }

    static R2ProfilePhotoStorage connect(R2ProfilePhotoProperties properties, URI endpoint) {
        var client = S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.of("auto"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())))
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(1))
                        .socketTimeout(Duration.ofSeconds(2)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true)
                        .chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(config -> config.apiCallAttemptTimeout(Duration.ofSeconds(3))
                        .apiCallTimeout(TOTAL_TIMEOUT)
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(2).build()))
                .build();
        String destination = RequestFingerprint.builder("R2_PROFILE_PHOTO_DESTINATION")
                .text("endpoint", endpoint.toString()).text("bucket", properties.bucket()).build().digest();
        return new R2ProfilePhotoStorage(client, properties.bucket(), destination);
    }

    @Override
    public Optional<String> destinationFingerprint() {
        return Optional.ofNullable(destination);
    }

    @Override
    public void put(UUID revision, byte[] jpeg) {
        if (jpeg.length < 1 || jpeg.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid stored photo size");
        }
        try {
            requireClient().putObject(request -> request.bucket(bucket).key(key(revision)).ifNoneMatch("*")
                            .contentType(JPEG).cacheControl("no-store").contentMD5(contentMd5(jpeg)),
                    RequestBody.fromBytes(jpeg));
        } catch (SdkException failure) {
            throw new Unavailable();
        }
    }

    @Override
    public Optional<byte[]> get(UUID revision, int size) {
        if (size < 1 || size > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid stored photo size");
        }
        long started = System.nanoTime();
        try {
            return requireClient().getObject(request -> request.bucket(bucket).key(key(revision)),
                    (response, stream) -> {
                        if (!JPEG.equals(response.contentType())
                                || response.contentLength() != null && response.contentLength() != size) {
                            stream.abort();
                            throw new Unavailable();
                        }
                        byte[] data = new byte[size];
                        try {
                            int offset = 0;
                            while (offset < size) {
                                int count = stream.read(data, offset, Math.min(8192, size - offset));
                                if (count <= 0 || System.nanoTime() - started >= TOTAL_TIMEOUT.toNanos()) {
                                    throw new Unavailable();
                                }
                                offset += count;
                            }
                            if (stream.read() != -1 || System.nanoTime() - started >= TOTAL_TIMEOUT.toNanos()) {
                                throw new Unavailable();
                            }
                            return Optional.of(data);
                        } catch (IOException | RuntimeException failure) {
                            stream.abort();
                            throw new Unavailable();
                        }
                    });
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) {
                return Optional.empty();
            }
            throw new Unavailable();
        } catch (SdkException failure) {
            throw new Unavailable();
        }
    }

    @Override
    public void delete(UUID revision) {
        try {
            requireClient().deleteObject(request -> request.bucket(bucket).key(key(revision)));
        } catch (S3Exception failure) {
            if (failure.statusCode() != 404 || failure.awsErrorDetails() == null
                    || !"NoSuchKey".equals(failure.awsErrorDetails().errorCode())) {
                throw new Unavailable();
            }
        } catch (SdkException failure) {
            throw new Unavailable();
        }
    }

    private S3Client requireClient() {
        if (client == null) {
            throw new Unavailable();
        }
        return client;
    }

    private static String key(UUID revision) {
        return "profile-photos/" + java.util.Objects.requireNonNull(revision);
    }

    private static String contentMd5(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Content-MD5 unavailable");
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
    }
}
