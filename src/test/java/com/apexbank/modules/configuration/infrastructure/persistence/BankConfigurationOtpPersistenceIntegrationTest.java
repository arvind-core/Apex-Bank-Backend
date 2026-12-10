package com.apexbank.modules.configuration.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.configuration.support.BankConfigurationOtpTestSupport.insertConfiguration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class BankConfigurationOtpPersistenceIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void flywayV6MigrationIsApplied() {

        Boolean applied = jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM flyway_schema_history
                    WHERE version = '6'
                      AND script =
                          'V6__create_bank_configuration.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single();

        assertThat(applied).isTrue();
    }

    @Test
    void rejectsDuplicateSingletonConfiguration() {

        insertConfiguration(jdbcClient, 1, 6, 300, 5, 120, 30);

        assertThatThrownBy(() ->
                insertConfiguration(jdbcClient, 1, 6, 300, 5, 120, 30))
                .isInstanceOf(
                        DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "2, 6, 300, 5, 120, 30",
            "1, 3, 300, 5, 120, 30",
            "1, 9, 300, 5, 120, 30",
            "1, 6, 29, 5, 120, 10",
            "1, 6, 901, 5, 120, 30",
            "1, 6, 300, 0, 120, 30",
            "1, 6, 300, 11, 120, 30",
            "1, 6, 300, 5, 29, 30",
            "1, 6, 300, 5, 601, 30",
            "1, 6, 300, 5, 120, 0",
            "1, 6, 300, 5, 120, -1",
            "1, 6, 300, 5, 120, 300",
            "1, 6, 300, 5, 120, 301"
    })
    void rejectsInvalidDatabaseConfiguration(
            int id,
            int length,
            int validity,
            int attempts,
            int consumption,
            int cooldown
    ) {

        assertThatThrownBy(() -> insertConfiguration(
                jdbcClient,
                id,
                length,
                validity,
                attempts,
                consumption,
                cooldown
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

}
