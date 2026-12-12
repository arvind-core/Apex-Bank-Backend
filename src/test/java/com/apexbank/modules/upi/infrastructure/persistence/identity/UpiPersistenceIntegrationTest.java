package com.apexbank.modules.upi.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.upi.support.UpiTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(properties = "apexbank.upi.bank-suffix=upi-test")
class UpiPersistenceIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Test
    void flywayV9MigrationIsApplied() {

        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM flyway_schema_history
                    WHERE version = '9'
                      AND script = 'V9__create_upi_table.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single()).isTrue();
    }

    @Test
    void schemaMatchesExpectedDefinition() {

        Map<String, String> columns = jdbc.sql("""
                SELECT column_name, udt_name, is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'upi'
                """)
                .query((rs, rowNum) -> Map.entry(
                        rs.getString("column_name"),
                        rs.getString("udt_name")
                                + ":"
                                + rs.getString("is_nullable")
                ))
                .list()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue
                ));

        assertThat(columns)
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "id", "uuid:NO",
                        "customer_id", "uuid:NO",
                        "upi_address", "text:NO",
                        "type", "varchar:NO",
                        "status", "varchar:NO",
                        "account_id", "uuid:YES",
                        "custom_primary", "bool:NO",
                        "created_at", "timestamptz:NO",
                        "updated_at", "timestamptz:NO"
                ));
    }

    @Test
    void defaultIdentityUsesPartialUniqueIndex() {

        String definition = jdbc.sql("""
                SELECT pg_get_indexdef(indexrelid)
                FROM pg_index
                WHERE indexrelid =
                    'uk_upi_default_phone_customer'::regclass
                  AND indisunique
                  AND indpred IS NOT NULL
                """)
                .query(String.class)
                .single();

        assertThat(definition)
                .contains("UNIQUE INDEX")
                .contains("(customer_id)")
                .contains("WHERE")
                .contains("DEFAULT_PHONE");
    }

    @Test
    void acceptsValidReservedDefaultIdentity() {

        transaction().executeWithoutResult(status -> {

            UUID customerId = createCustomer(
                    jdbc, provisioner, UUID.randomUUID(), PHONE
            );

            insertReserved(jdbc, customerId, ADDRESS);

            assertThat(upiCount(jdbc, customerId))
                    .isEqualTo(1);

            status.setRollbackOnly();
        });
    }

    @Test
    void rejectsNonexistentCustomer() {

        assertSqlState(
                () -> transaction().executeWithoutResult(status ->
                        insertReserved(
                                jdbc, UUID.randomUUID(), ADDRESS
                        )
                ),
                "23503"
        );
    }

    @Test
    void rejectsDuplicateAddressAcrossCustomers() {

        assertSqlState(
                () -> transaction().executeWithoutResult(status -> {

                    UUID first = createCustomer(
                            jdbc, provisioner,
                            UUID.randomUUID(), PHONE
                    );

                    UUID second = createCustomer(
                            jdbc, provisioner,
                            UUID.randomUUID(), "8765432109"
                    );

                    insertReserved(jdbc, first, ADDRESS);
                    insertReserved(jdbc, second, ADDRESS);
                }),
                "23505"
        );
    }

    @Test
    void rejectsSecondDefaultIdentityWithDifferentAddress() {

        assertSqlState(
                () -> transaction().executeWithoutResult(status -> {

                    UUID customerId = createCustomer(
                            jdbc, provisioner,
                            UUID.randomUUID(), PHONE
                    );

                    insertReserved(jdbc, customerId, ADDRESS);

                    insertReserved(
                            jdbc,
                            customerId,
                            PHONE + "@other-test"
                    );
                }),
                "23505"
        );
    }

    @ParameterizedTest
    @MethodSource("invalidRows")
    void rejectsInvalidDatabaseState(
            String address,
            String type,
            String upiStatus,
            UUID accountId,
            String createdAt,
            String updatedAt,
            String expectedSqlState
    ) {

        assertSqlState(
                () -> transaction().executeWithoutResult(status -> {

                    UUID customerId = createCustomer(
                            jdbc, provisioner,
                            UUID.randomUUID(), PHONE
                    );

                    insertRaw(
                            jdbc,
                            customerId,
                            address,
                            type,
                            upiStatus,
                            accountId,
                            createdAt,
                            updatedAt
                    );
                }),
                expectedSqlState
        );
    }

    private static Stream<Arguments> invalidRows() {

        return Stream.of(

                Arguments.of(
                        ADDRESS, "CUSTOM", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "ACTIVE", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        UUID.randomUUID(),
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        "", "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        "5123456789@upi-test",
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        PHONE + "@upi@test",
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        PHONE + "@UPI",
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        PHONE + "@upi-test\n",
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        PHONE + "@upi test",
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        PHONE + "@" + "a".repeat(64),
                        "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        null, "infinity", NOW, "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        null, NOW, "infinity", "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        null, "-infinity", NOW, "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        null, NOW, "-infinity", "23514"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED",
                        null, NOW, "2026-12-05T10:00:00Z", "23514"
                ),

                Arguments.of(
                        null, "DEFAULT_PHONE", "RESERVED", null,
                        NOW, NOW, "23502"
                ),

                Arguments.of(
                        ADDRESS, null, "RESERVED", null,
                        NOW, NOW, "23502"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", null, null,
                        NOW, NOW, "23502"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED", null,
                        null, NOW, "23502"
                ),

                Arguments.of(
                        ADDRESS, "DEFAULT_PHONE", "RESERVED", null,
                        NOW, null, "23502"
                )
        );
    }

    @Test
    void rejectsMissingCustomerReference() {

        assertSqlState(
                () -> transaction().executeWithoutResult(status ->
                        insertReserved(jdbc, null, ADDRESS)
                ),
                "23502"
        );
    }

    private TransactionTemplate transaction() {

        return new TransactionTemplate(transactionManager);
    }
}