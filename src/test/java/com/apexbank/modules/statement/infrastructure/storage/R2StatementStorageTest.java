package com.apexbank.modules.statement.infrastructure.storage;

import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class R2StatementStorageTest {
    @Test
    void checksImmutableKeyBindingBoundedBodyAndPrivateExactOperations() throws Exception {
        try (var fixture = new StatementS3Fixture()) {
            var storage = fixture;
            byte[] bytes = "\"Apex Bank Account Statement\",,,,,,,\r\n".getBytes(StandardCharsets.UTF_8);
            UUID id = UUID.randomUUID();
            var object = new StatementObject(id, UUID.randomUUID(), Format.CSV, "statements/" + id + ".csv",
                    bytes.length, StatementS3Fixture.DESTINATION);
            storage.put(object, bytes);
            assertThatThrownBy(() -> storage.put(object, bytes)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThat(storage.get(object)).hasValueSatisfying(body -> assertThat(body).isEqualTo(bytes));
            fixture.wrongBinding = true;
            assertThatThrownBy(() -> storage.get(object)).isInstanceOf(StatementStorage.Unavailable.class);
            fixture.wrongBinding = false;
            fixture.partial = true;
            assertThatThrownBy(() -> storage.get(object)).isInstanceOf(StatementStorage.Unavailable.class);
            fixture.partial = false;
            fixture.failGet = true;
            assertThatThrownBy(() -> storage.get(object)).isInstanceOf(StatementStorage.Unavailable.class);
            fixture.failGet = false;
            var photo = new StatementObject(id, object.requestId(), Format.CSV, "profile-photos/" + id,
                    bytes.length, object.destination());
            var moved = new StatementObject(id, object.requestId(), Format.CSV, object.key(), bytes.length,
                    new StatementObject.Destination(object.destination().account(), "another-bucket"));
            int before = fixture.calls().size();
            assertThatThrownBy(() -> storage.delete(photo)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThatThrownBy(() -> storage.get(moved)).isInstanceOf(StatementStorage.Unavailable.class);
            assertThat(fixture.calls()).hasSize(before);
            storage.delete(object);
            storage.delete(object);
            assertThat(storage.get(object)).isEmpty();
            assertThat(fixture.calls()).allMatch(call -> call.endsWith("/" + object.key()));
        }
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
}
