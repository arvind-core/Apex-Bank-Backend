package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.insertAccount;
import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.insertCustomer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ProfilePhotoMigrationIntegrationTest {
    @Autowired DataSource dataSource;
    @Autowired PostgreSQLContainer postgres;
    @Autowired JdbcClient jdbc;

    @Test
    void preservesPopulatedV77ReferencesAndRejectsNewPartialManagedStates() {
        String schema = "profile_photo_upgrade";
        var migration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        var old = migration.target("77").load();
        assertThat(old.migrate().migrationsExecuted).isEqualTo(77);
        var schemaData = new PGSimpleDataSource();
        schemaData.setUrl(postgres.getJdbcUrl());
        schemaData.setUser(postgres.getUsername());
        schemaData.setPassword(postgres.getPassword());
        schemaData.setCurrentSchema(schema);
        JdbcClient oldRows = JdbcClient.create(schemaData);
        UUID legacy = insertCustomer(oldRows, insertAccount(oldRows, "CUSTOMER"), "legacy@example.test", "9700000101", null);
        UUID blank = insertCustomer(oldRows, insertAccount(oldRows, "CUSTOMER"), "blank@example.test", "9700000102", null);
        String reference = "profile-photos/" + UUID.randomUUID();
        oldRows.sql("UPDATE customer SET profile_photo_object_key = :key WHERE id = :customer")
                .param("key", reference).param("customer", legacy).update();

        var updated = migration.target("78").load();
        assertThat(updated.migrate().migrationsExecuted).isOne();
        updated.validate();
        assertThat(oldRows.sql("""
                SELECT profile_photo_object_key = :reference AND profile_photo_revision IS NULL
                    AND profile_photo_size IS NULL AND profile_photo_updated_at IS NULL
                    AND phone_number = '9700000101' AND email = 'legacy@example.test' AS unchanged
                FROM customer WHERE id = :customer
                """).param("reference", reference).param("customer", legacy).query(Boolean.class).single()).isTrue();
        assertThat(oldRows.sql("SELECT count(*) FROM profile_photo_object").query(Integer.class).single()).isZero();
        assertThatThrownBy(() -> oldRows.sql("UPDATE customer SET profile_photo_size = 10 WHERE id = :customer")
                .param("customer", blank).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> oldRows.sql("UPDATE customer SET profile_photo_object_key = :key WHERE id = :customer")
                .param("key", "profile-photos/" + UUID.randomUUID()).param("customer", blank).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(oldRows.sql("UPDATE customer SET nickname = 'Updated' WHERE id = :customer")
                .param("customer", legacy).update()).isOne();
    }

    @Test
    void appliesV78AndValidatesACompleteFreshSchema() {
        var fresh = Flyway.configure().dataSource(dataSource).load();
        fresh.validate();
        assertThat(fresh.info().pending()).isEmpty();
        assertThat(jdbc.sql("SELECT success FROM flyway_schema_history WHERE version = '78'")
                .query(Boolean.class).single()).isTrue();
    }
}
