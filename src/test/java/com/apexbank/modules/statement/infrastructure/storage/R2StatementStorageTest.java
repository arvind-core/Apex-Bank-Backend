package com.apexbank.modules.statement.infrastructure.storage;

import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.domain.StatementChecksum;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.domain.StatementReport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class R2StatementStorageTest {
    @ParameterizedTest
    @EnumSource(Format.class)
    void rejectsSameLengthReplacementWithOriginalMetadataAndFormatBoundaries(Format format) throws Exception {
        try (var storage = new StatementS3Fixture()) {
            byte[] bytes = (format == Format.PDF ? "%PDF-1.7\noriginal\n%%EOF\n"
                    : "\"Apex Bank Account Statement\",original\r\n").getBytes(StandardCharsets.US_ASCII);
            UUID id = UUID.randomUUID();
            var object = new StatementObject(id, UUID.randomUUID(), format,
                    "statements/" + id + (format == Format.PDF ? ".pdf" : ".csv"),
                    bytes.length, StatementS3Fixture.DESTINATION, StatementChecksum.compute(bytes));
            storage.put(object, bytes);
            storage.alterByte(object.key(), bytes.length - 9);
            assertThatThrownBy(() -> storage.get(object)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
        }
    }

    @Test
    void checksImmutableKeyBindingBoundedBodyAndPrivateExactOperations() throws Exception {
        try (var fixture = new StatementS3Fixture()) {
            var storage = fixture;
            byte[] bytes = "\"Apex Bank Account Statement\",,,,,,,\r\n".getBytes(StandardCharsets.UTF_8);
            UUID id = UUID.randomUUID();
            var object = new StatementObject(id, UUID.randomUUID(), Format.CSV, "statements/" + id + ".csv",
                    bytes.length, StatementS3Fixture.DESTINATION, StatementChecksum.compute(bytes));
            storage.put(object, bytes);
            assertThatThrownBy(() -> storage.put(object, bytes)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThat(storage.get(object)).hasValueSatisfying(body -> assertThat(body).isEqualTo(bytes));
            fixture.wrongBinding = true;
            assertThatThrownBy(() -> storage.get(object)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            fixture.wrongBinding = false;
            fixture.wrongArtifact = true;
            assertThatThrownBy(() -> storage.get(object)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            fixture.wrongArtifact = false;
            fixture.partial = true;
            assertThatThrownBy(() -> storage.get(object)).isInstanceOf(StatementStorage.Unavailable.class);
            fixture.partial = false;
            fixture.failGet = true;
            assertThatThrownBy(() -> storage.get(object)).isInstanceOf(StatementStorage.Unavailable.class);
            fixture.failGet = false;
            fixture.replaceBytes(object.key(), new byte[StatementReport.MAX_BYTES + 1]);
            assertThatThrownBy(() -> storage.get(object)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            var photo = new StatementObject(id, object.requestId(), Format.CSV, "profile-photos/" + id,
                    bytes.length, object.destination(), object.checksum());
            var moved = new StatementObject(id, object.requestId(), Format.CSV, object.key(), bytes.length,
                    new StatementObject.Destination(object.destination().account(), "another-bucket"), object.checksum());
            var otherAccount = new StatementObject(id, object.requestId(), Format.CSV, object.key(), bytes.length,
                    new StatementObject.Destination("d".repeat(32), object.destination().bucket()), object.checksum());
            var legacy = new StatementObject(id, object.requestId(), Format.CSV, object.key(), bytes.length,
                    object.destination(), null);
            int before = fixture.calls().size();
            assertThatThrownBy(() -> storage.delete(photo)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThatThrownBy(() -> storage.get(photo)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThatThrownBy(() -> storage.get(moved)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThatThrownBy(() -> storage.get(otherAccount)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThatThrownBy(() -> storage.get(legacy)).isExactlyInstanceOf(StatementStorage.IntegrityFailure.class);
            assertThat(fixture.calls()).hasSize(before);
            storage.delete(legacy);
            storage.delete(object);
            assertThat(storage.get(object)).isEmpty();
            assertThat(fixture.calls()).allMatch(call -> call.endsWith("/" + object.key()));
        }
    }

    @Test
    void checksumIsAContentValueWithDefensiveCopiesAndRedactedOutput() throws Exception {
        byte[] contents = "synthetic statement".getBytes(StandardCharsets.US_ASCII);
        byte[] source = MessageDigest.getInstance("SHA-256").digest(contents);
        var first = StatementChecksum.read(source).orElseThrow();
        var second = StatementChecksum.compute(contents);
        String hex = HexFormat.of().formatHex(source);
        source[0] ^= 1;
        byte[] exported = first.bytes();
        exported[1] ^= 1;
        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
        assertThat(first.matches(contents)).isTrue();
        assertThat(first.toString()).isEqualTo("StatementChecksum[REDACTED]").doesNotContain(hex);
        assertThat(StatementChecksum.read(null)).isEmpty();
        assertThat(StatementChecksum.read(new byte[31])).isEmpty();
        assertThat(StatementChecksum.read(new byte[33])).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "local,test", "prod", "local,prod", "default"})
    void liveClientRequiresUnmixedLocalOptIn(String profile) {
        new ApplicationContextRunner().withUserConfiguration(StatementStorageConfiguration.class)
                .withPropertyValues("spring.profiles.active=" + profile, "apexbank.statement.storage-enabled=true",
                        "apexbank.customer.profile.r2.enabled=true", "apexbank.customer.profile.r2.account-id=" + "a".repeat(32),
                        "apexbank.customer.profile.r2.bucket=statement-test",
                        "apexbank.customer.profile.r2.access-key-id=" + "b".repeat(32),
                        "apexbank.customer.profile.r2.secret-access-key=" + "c".repeat(64))
                .run(context -> assertThat(context.getBean(StatementStorage.class).destination()).isEmpty());
    }

    @org.junit.jupiter.api.Test
    void productionDestinationRequiresExplicitActivationAndCompleteCredentials() {
        var runner = new ApplicationContextRunner().withUserConfiguration(StatementStorageConfiguration.class)
                .withPropertyValues("spring.profiles.active=prod", "apexbank.statement.storage-enabled=true",
                        "apexbank.customer.profile.r2.enabled=true", "apexbank.customer.profile.r2.account-id=" + "a".repeat(32),
                        "apexbank.customer.profile.r2.bucket=private-test",
                        "apexbank.customer.profile.r2.access-key-id=" + "b".repeat(32));
        runner.run(context -> assertThat(context.getBean(StatementStorage.class).destination()).isEmpty());
        var active = runner.withPropertyValues("apexbank.production.enabled=true");
        active.run(context -> assertThat(context).hasFailed());
        var valid = active.withPropertyValues("apexbank.customer.profile.r2.secret-access-key=" + "c".repeat(64));
        valid.run(context -> assertThat(context.getBean(StatementStorage.class).destination()).isPresent());
        valid.withPropertyValues("apexbank.customer.profile.r2.bucket=unsafe/path")
                .run(context -> assertThat(context).hasFailed());
        valid.withPropertyValues("spring.profiles.active=local,prod")
                .run(context -> assertThat(context.getBean(StatementStorage.class).destination()).isEmpty());
    }
}
