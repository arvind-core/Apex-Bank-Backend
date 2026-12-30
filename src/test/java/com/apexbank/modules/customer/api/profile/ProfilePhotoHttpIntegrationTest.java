package com.apexbank.modules.customer.api.profile;

import com.apexbank.shared.security.ProductionHttpFixture;
import com.apexbank.modules.notification.NotificationAssertions;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation.Source;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoImages;
import com.apexbank.modules.customer.application.photo.ProfilePhotoStorage;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import com.apexbank.shared.redis.RedisStringStore;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.customer.profile.http-enabled=true",
        "apexbank.account.http-enabled=true",
        "apexbank.auth.jwt.enabled=true",
        "apexbank.upi.bank-suffix=profile.test",
        "server.forward-headers-strategy=none",
        "server.address=127.0.0.1"
})
@Import({TestcontainersConfiguration.class, ProfilePhotoHttpIntegrationTest.Infrastructure.class})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class ProfilePhotoHttpIntegrationTest extends DebitCardFixtures {
    private static final String UPLOAD = "/api/v1/customers/me/profile-photo";
    private static final String PROFILE = "/api/v1/customers/me";
    private static final String VERIFY = "/api/v1/transfers/verify-recipient";
    private static final String BOUNDARY = "apex-photo-http-test";
    private static final String MULTIPART = "multipart/form-data; boundary=" + BOUNDARY;

    @Autowired private NotificationReconciliation notificationReconciliation;
    @Autowired MockMvc mvc;
    @Autowired TokenOperations tokens;
    @Autowired JsonMapper json;
    @Autowired TestClock clock;
    @Autowired StringRedisTemplate redis;
    @Autowired ChangeDefaultPhoneUpi changeMapping;
    @Autowired DefaultPhoneUpi defaultPhone;
    @LocalServerPort int port;
    @MockitoBean ProfilePhotoStorage storage;
    @MockitoSpyBean RedisStringStore grantRedis;
    private final Map<UUID, byte[]> images = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        var random = new SecureRandom();
        for (String key : List.of("access-signing-key", "refresh-signing-key")) {
            byte[] secret = new byte[32];
            random.nextBytes(secret);
            String encoded = Base64.getEncoder().encodeToString(secret);
            registry.add("apexbank.auth.jwt." + key, () -> encoded);
        }
    }

    @BeforeEach
    void provider() {
        clock.now.set(Instant.now());
        images.clear();
        when(storage.destinationFingerprint()).thenReturn(Optional.of("e".repeat(64)));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(images.putIfAbsent(invocation.getArgument(0), invocation.getArgument(1))).isNull();
            return null;
        }).when(storage).put(any(UUID.class), any(byte[].class));
        when(storage.get(any(UUID.class), anyInt())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Optional.ofNullable(images.get(invocation.getArgument(0)));
        });
    }

    @Test
    void servesOnlyTheOwnersCurrentVersionAndRemovesIdempotently(CapturedOutput output) throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        Actor other = actor(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        var profile = body(mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())).path("profilePhoto");
        assertThat(profile).isEqualTo(json.readTree("{\"available\":false}"));

        String createKey = key();
        byte[] blue = png(Color.BLUE);
        var creation = body(ProductionHttpFixture.proxy(mvc).perform(request(HttpMethod.POST, UPLOAD)
                .content(multipartBytes("photo", "image/png", blue, true)).contentType(MULTIPART)
                .header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", createKey))
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")));
        String firstView = url(creation);
        NotificationAssertions.reconcile(notificationReconciliation, Source.AUDIT);
        UUID customer = jdbc.sql("SELECT id FROM customer WHERE user_account_id = :owner")
                .param("owner", owner.userId()).query(UUID.class).single();
        NotificationAssertions.expect(jdbc, NotificationType.PROFILE_CHANGED, customer, owner.userId());
        assertThat(creation.propertyNames()).containsExactlyInAnyOrder("available", "url", "updatedAt");
        String ownView = url(body(mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk())).path("profilePhoto"));
        assertThat(ownView).isNotEqualTo(firstView);
        String token = firstView.substring(ProfilePhotoAccess.VIEW_ROOT.length());
        String digest = ProfilePhotoImages.sha256(Base64.getUrlDecoder().decode(token));
        String redisKey = "profile-photo:view:" + digest;
        assertThat(redis.getExpire(redisKey, TimeUnit.SECONDS)).isBetween(295L, 300L);
        assertThat(redis.opsForValue().get(redisKey)).doesNotContain(token, "profile-photos/", "jpeg");
        expectUnavailable(firstView, bearer(other));
        mvc.perform(get(firstView)).andExpect(status().isUnauthorized());
        mvc.perform(get(firstView).header(HttpHeaders.AUTHORIZATION, bearer(admin))).andExpect(status().isForbidden());
        mvc.perform(head(firstView).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        byte[] first = getPhoto(ownView, bearer);

        upload(HttpMethod.POST, bearer, createKey, "image/png", png(Color.RED)).andExpect(status().isConflict());
        var replacement = body(upload(HttpMethod.PUT, bearer, key(), "application/octet-stream", png(Color.GREEN))
                .andExpect(status().isOk()));
        assertThat(getPhoto(url(replacement), bearer)).isNotEqualTo(first);
        expectUnavailable(firstView, bearer);
        assertThat(body(upload(HttpMethod.POST, bearer, createKey, "image/png", blue).andExpect(status().isCreated())))
                .isEqualTo(json.createObjectNode().put("available", false).put("updatedAt", creation.path("updatedAt").asString()));

        String removeKey = key();
        remove(bearer, removeKey).andExpect(status().isNoContent());
        remove(bearer, removeKey).andExpect(status().isNoContent());
        expectUnavailable(url(replacement), bearer);
        String newView = url(body(upload(HttpMethod.POST, bearer, key(), "image/png", blue).andExpect(status().isCreated())));
        remove(bearer, removeKey).andExpect(status().isNoContent());
        assertThat(getPhoto(newView, bearer)).isEqualTo(first);
        remove(bearer, null).andExpect(status().isNoContent());
        remove(bearer, null).andExpect(status().isNoContent());
        String logs = output.getAll();
        assertThat(List.of(token, digest, firstView, "file-secret.png").stream().noneMatch(logs::contains))
                .as("logs omit grant material and the submitted filename").isTrue();
        assertThat(java.util.regex.Pattern.compile("profile-photos/[0-9a-f-]{36}").matcher(logs).find())
                .as("logs omit object keys").isFalse();
    }

    @Test
    void embeddedTomcatParsesPostAndPutAndRejectsInputAfterSecurity() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        String bearer = bearer(owner);
        byte[] png = png(Color.BLUE);
        byte[] good = multipartBytes("photo", "image/png", png, true);
        byte[] duplicate = join(multipartBytes("photo", "image/png", png, false), good);
        byte[] anonymousPart = join(("--" + BOUNDARY + "\r\nContent-Type: text/plain\r\n\r\nignored\r\n")
                .getBytes(StandardCharsets.US_ASCII), good);
        byte[] trailingData = join(good, "unexpected".getBytes(StandardCharsets.US_ASCII));
        byte[] headerTooLong = multipartBytes("photo", "image/png" + " ".repeat(700), png, true);
        byte[] badEnding = multipartBytes("photo", "image/png", png, false);
        byte[] noFile = multipartBytes("description", "image/png", png, true);
        byte[] overFile = multipartBytes("photo", "image/png", new byte[2_097_153], true);
        byte[] overRequest = join(new byte[2_359_297], good);
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            assertHttpError(send(http, "POST", null, MULTIPART, duplicate, false), 401, "AUTHENTICATION_REQUIRED");
            assertHttpError(send(http, "PUT", bearer(admin), MULTIPART, headerTooLong, false), 403, "ACCESS_DENIED");
            assertHttpError(send(http, "PUT", bearer, MULTIPART, good, true), 404, "PROFILE_PHOTO_NOT_FOUND");
            for (String method : List.of("POST", "PUT")) {
                assertHttpError(send(http, method, bearer, MULTIPART, duplicate, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, anonymousPart, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, trailingData, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, headerTooLong, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, badEnding, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, noFile, false), 400, "VALIDATION_FAILED");
                assertHttpError(send(http, method, bearer, MULTIPART, overFile, true), 413, "PROFILE_PHOTO_TOO_LARGE");
                assertHttpError(send(http, method, bearer, MULTIPART, overRequest, false), 413, "PROFILE_PHOTO_TOO_LARGE");
                assertHttpError(send(http, method, bearer, MULTIPART, overRequest, true), 413, "PROFILE_PHOTO_TOO_LARGE");
                assertHttpError(send(http, method, bearer, "application/json", png, false), 415, "UNSUPPORTED_MEDIA_TYPE");
            }
            byte[] atLimit = multipartBytes("photo", "image/png", padPng(png), true);
            assertThat(send(http, "POST", bearer, MULTIPART, atLimit, true).statusCode()).isEqualTo(201);
            assertHttpError(send(http, "POST", bearer, MULTIPART, good, false), 409, "PROFILE_PHOTO_CONFLICT");
            assertThat(send(http, "PUT", bearer, MULTIPART, good, true).statusCode()).isEqualTo(200);
            remove(bearer, key()).andExpect(status().isNoContent());
            clock.now.updateAndGet(now -> now.plusSeconds(301));
            assertHttpError(send(http, "POST", bearer, MULTIPART, good, false), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    @Test
    void rejectsAmbiguousMockRequestsAndHandlesStorageUnavailable() throws Exception {
        String bearer = bearer(actor(UserRole.CUSTOMER));
        byte[] bytes = png(Color.BLUE);
        byte[] body = multipartBytes("photo", "image/png", bytes, true);
        mvc.perform(post(UPLOAD).content(body).contentType(MULTIPART).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest());
        mvc.perform(post(UPLOAD).content(body).contentType(MULTIPART).header(HttpHeaders.AUTHORIZATION, bearer)
                        .header("Idempotency-Key", key(), key())).andExpect(status().isBadRequest());
        upload(HttpMethod.POST, bearer, key(), "image/jpeg", bytes).andExpect(status().isUnsupportedMediaType());
        upload(HttpMethod.POST, bearer, key(), "image/png", new byte[0]).andExpect(status().isBadRequest());
        mvc.perform(delete(UPLOAD).content("x").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest());
        when(storage.destinationFingerprint()).thenReturn(Optional.empty());
        upload(HttpMethod.POST, bearer, key(), "image/png", bytes).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PROFILE_PHOTO_UNAVAILABLE"));
        remove(bearer, key()).andExpect(status().isNoContent());
        verify(storage, never()).put(any(), any());
    }

    @Test
    void expiresAtExactlyFiveMinutesAndDegradesOnRedisOrR2Failure() throws Exception {
        Actor owner = actor(UserRole.CUSTOMER);
        var created = body(upload(HttpMethod.POST, bearer(owner), key(), "image/png", png(Color.BLUE))
                .andExpect(status().isCreated()));
        String view = url(created);
        clock.now.updateAndGet(now -> now.plusSeconds(299));
        getPhoto(view, bearer(owner));
        clock.now.updateAndGet(now -> now.plusSeconds(1));
        expectUnavailable(view, bearer(owner));

        String fresh = url(body(mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk())).path("profilePhoto"));
        when(storage.get(any(UUID.class), anyInt())).thenThrow(new ProfilePhotoStorage.Unavailable());
        expectUnavailable(fresh, bearer(owner));
        var stillVisible = body(mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk())).path("profilePhoto");
        assertThat(stillVisible.path("available").asBoolean()).isTrue();

        var failure = new RedisConnectionFailureException("Synthetic Redis outage");
        doThrow(failure).when(grantRedis).set(startsWith("profile-photo:view:"), anyString(), any(Duration.class));
        doThrow(failure).when(grantRedis).get(startsWith("profile-photo:view:"));
        expectUnavailable(fresh, bearer(owner));
        assertThat(body(mvc.perform(get(PROFILE).header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk())).path("profilePhoto")).isEqualTo(json.readTree("{\"available\":false}"));
        upload(HttpMethod.PUT, bearer(owner), key(), "image/png", png(Color.GREEN)).andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false)).andExpect(jsonPath("$.updatedAt").isNotEmpty());
    }

    @Test
    void phoneBindsToTheResolvedSameNameRecipientAndRejectsRemappingAndReuse() throws Exception {
        Actor payer = actor(UserRole.CUSTOMER);
        Actor original = actor(UserRole.CUSTOMER);
        Actor other = actor(UserRole.CUSTOMER);
        UUID receivingAccount = account(original, AccountType.SAVINGS);
        UUID remappedAccount = account(original, AccountType.CURRENT);
        UUID otherAccount = account(other, AccountType.SAVINGS);
        String firstPhone = phone(original);
        String otherPhone = phone(other);
        String payerBearer = bearer(payer);
        verifyPhone(payerBearer, firstPhone).andExpect(jsonPath("$.recipient.profilePhoto.available").value(false));
        var originalPhoto = body(upload(HttpMethod.POST, bearer(original), key(), "image/png", png(Color.BLUE))
                .andExpect(status().isCreated()));
        var otherPhoto = body(upload(HttpMethod.POST, bearer(other), key(), "image/png", png(Color.GREEN))
                .andExpect(status().isCreated()));

        var verified = body(verifyPhone(payerBearer, firstPhone)).path("recipient");
        var otherVerified = body(verifyPhone(payerBearer, otherPhone)).path("recipient");
        assertThat(verified.path("accountHolderName")).isEqualTo(otherVerified.path("accountHolderName"));
        assertThat(verified.propertyNames()).containsExactlyInAnyOrder("phoneNumber", "accountHolderName", "profilePhoto");
        verify(storage, never()).get(any(), anyInt());
        var first = verified.path("profilePhoto");
        String oldView = url(first);
        assertThat(first.path("expiresAt").asString()).isEqualTo(clock.instant().plusSeconds(300).toString());
        expectUnavailable(oldView, bearer(other));
        assertThat(getPhoto(oldView, payerBearer)).isEqualTo(getPhoto(url(originalPhoto), bearer(original)));
        assertThat(getPhoto(url(otherVerified.path("profilePhoto")), payerBearer))
                .isEqualTo(getPhoto(url(otherPhoto), bearer(other)));

        clock.now.updateAndGet(now -> now.plusSeconds(1));
        changeMapping.map(original, remappedAccount);
        expectUnavailable(oldView, payerBearer);
        String beforeReuse = url(body(verifyPhone(payerBearer, firstPhone)).path("recipient").path("profilePhoto"));
        reusePhone(original, other, remappedAccount, otherAccount, firstPhone);
        expectUnavailable(beforeReuse, payerBearer);
        String afterReuse = url(body(verifyPhone(payerBearer, firstPhone)).path("recipient").path("profilePhoto"));
        assertThat(getPhoto(afterReuse, payerBearer)).isEqualTo(getPhoto(url(otherPhoto), bearer(other)));
        assertThat(receivingAccount).isNotEqualTo(remappedAccount);

        jdbc.sql("UPDATE user_account SET status = 'INACTIVE' WHERE id = :id").param("id", other.userId()).update();
        expectUnavailable(afterReuse, payerBearer);
        verifyPhone(payerBearer, firstPhone).andExpect(jsonPath("$.recipient.profilePhoto.available").value(false));
        doThrow(new RedisConnectionFailureException("Synthetic Redis outage")).when(grantRedis)
                .set(startsWith("profile-photo:view:"), anyString(), any(Duration.class));
        verifyPhone(payerBearer, phone(original)).andExpect(jsonPath("$.recipient.profilePhoto.available").value(false));
    }

    private void reusePhone(Actor prior, Actor next, UUID priorAccount, UUID nextAccount, String reused) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            UUID first = customer(prior);
            UUID second = customer(next);
            defaultPhone.retireForReplacement(first, defaultPhone.observeReplacement(first, reused).upiId());
            defaultPhone.retireForReplacement(second, defaultPhone.observeReplacement(second, phone(next)).upiId());
            jdbc.sql("UPDATE customer SET phone_number = '9890000001' WHERE id = :id").param("id", first).update();
            jdbc.sql("UPDATE customer SET phone_number = :phone WHERE id = :id")
                    .param("phone", reused).param("id", second).update();
            defaultPhone.createReplacement(first, priorAccount);
            defaultPhone.createReplacement(second, nextAccount);
        });
    }

    private UUID customer(Actor actor) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :owner").param("owner", actor.userId())
                .query(UUID.class).single();
    }

    private String phone(Actor actor) {
        return jdbc.sql("SELECT phone_number FROM customer WHERE user_account_id = :owner").param("owner", actor.userId())
                .query(String.class).single();
    }

    private ResultActions verifyPhone(String bearer, String phone) throws Exception {
        return mvc.perform(post(VERIFY).header(HttpHeaders.AUTHORIZATION, bearer).contentType(MediaType.APPLICATION_JSON)
                        .content(json.createObjectNode().put("transferMethod", "PHONE").put("phoneNumber", phone).toString()))
                .andExpect(status().isOk());
    }

    private ResultActions upload(HttpMethod method, String bearer, String idempotency, String type, byte[] content)
            throws Exception {
        return mvc.perform(request(method, UPLOAD).content(multipartBytes("photo", type, content, true)).contentType(MULTIPART)
                .header(HttpHeaders.AUTHORIZATION, bearer).header("Idempotency-Key", idempotency));
    }

    private ResultActions remove(String bearer, String key) throws Exception {
        var delete = delete(UPLOAD).header(HttpHeaders.AUTHORIZATION, bearer);
        return mvc.perform(key == null ? delete : delete.header("Idempotency-Key", key));
    }

    private byte[] getPhoto(String path, String bearer) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer).accept(MediaType.IMAGE_JPEG))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_JPEG))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION)).andReturn().getResponse()
                .getContentAsByteArray();
    }

    private void expectUnavailable(String path, String bearer) throws Exception {
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer).accept(MediaType.IMAGE_JPEG))
                .andExpect(status().isNotFound()).andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("PROFILE_PHOTO_NOT_FOUND"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    private HttpResponse<byte[]> send(HttpClient http, String method, String bearer, String type, byte[] content,
                                      boolean chunked) throws Exception {
        var payload = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(content))
                : HttpRequest.BodyPublishers.ofByteArray(content);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + UPLOAD))
                .timeout(Duration.ofSeconds(10)).method(method, payload).header("Content-Type", type)
                .header("Idempotency-Key", key());
        if (bearer != null) {
            request.header(HttpHeaders.AUTHORIZATION, bearer);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private void assertHttpError(HttpResponse<byte[]> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).hasValueSatisfying(type ->
                assertThat(type).startsWith(MediaType.APPLICATION_JSON_VALUE));
        assertThat(response.headers().firstValue(HttpHeaders.CACHE_CONTROL)).hasValueSatisfying(cache ->
                assertThat(cache).contains("no-store"));
        var body = json.readTree(response.body());
        assertThat(body.path("code").asString()).isEqualTo(code);
        assertThat(response.headers().firstValue("X-Trace-Id")).contains(body.path("traceId").asString());
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain(BOUNDARY, "file-secret.png");
    }

    private String bearer(Actor actor) {
        return "Bearer " + tokens.issueAccessToken(actor.userId(), UserRole.valueOf(actor.role())).tokenValue();
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private static String url(JsonNode photo) {
        assertThat(photo.path("available").asBoolean()).isTrue();
        String url = photo.path("url").asString();
        assertThat(url).matches(ProfilePhotoAccess.VIEW_ROOT + "[A-Za-z0-9_-]{43}");
        return url;
    }

    private static byte[] multipartBytes(String name, String type, byte[] content, boolean complete) {
        String headers = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + name
                + "\"; filename=\"file-secret.png\"\r\nContent-Type: " + type + "\r\n\r\n";
        String ending = complete ? "\r\n--" + BOUNDARY + "--\r\n" : "\r\n";
        return join(headers.getBytes(StandardCharsets.US_ASCII), content, ending.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] padPng(byte[] bytes) throws Exception {
        byte[] type = "npAd".getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[2_097_152 - bytes.length - 12];
        var checksum = new CRC32();
        checksum.update(type);
        checksum.update(payload);
        var chunk = java.nio.ByteBuffer.allocate(payload.length + 12)
                .putInt(payload.length).put(type).put(payload).putInt((int) checksum.getValue()).array();
        return join(java.util.Arrays.copyOf(bytes, 33), chunk, java.util.Arrays.copyOfRange(bytes, 33, bytes.length));
    }

    private static byte[] join(byte[]... fields) {
        var buffer = new ByteArrayOutputStream();
        for (byte[] value : fields) {
            buffer.writeBytes(value);
        }
        return buffer.toByteArray();
    }

    private static byte[] png(Color color) throws Exception {
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color.getRGB());
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(image, "PNG", buffer);
        return buffer.toByteArray();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean @ServiceConnection(name = "redis")
        GenericContainer<?> profileRedis() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
        }

        @Bean @Primary TestClock profileClock() {
            return new TestClock();
        }
    }

    static final class TestClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        @Override public Instant instant() { return now.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
