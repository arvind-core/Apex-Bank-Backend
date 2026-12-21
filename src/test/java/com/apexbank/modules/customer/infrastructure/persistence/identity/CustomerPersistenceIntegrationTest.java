package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import com.apexbank.modules.customer.infrastructure.persistence.preferences.CustomerPreferencesRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.*;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class CustomerPersistenceIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private CustomerPreferencesRepository preferencesRepository;

    @Autowired
    private CustomerIdentityService customerIdentityService;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private Clock clock;

    @Test
    void flywayV7IsAppliedSuccessfully() {
        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM flyway_schema_history
                    WHERE version = '7'
                      AND script =
                          'V7__create_customer_identity_tables.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single()).isTrue();
    }

    @Test
    void customerSchemaMatchesExpectedColumnsAndNullability() {
        assertThat(columns("customer"))
                .containsExactlyInAnyOrderEntriesOf(
                        Map.ofEntries(
                                entry("id", "uuid:NO"),
                                entry("user_account_id", "uuid:NO"),
                                entry("user_account_role", "varchar:NO"),
                                entry("full_name", "varchar:NO"),
                                entry("date_of_birth", "date:NO"),
                                entry("email", "varchar:NO"),
                                entry("phone_number", "text:NO"),
                                entry("address_line1", "varchar:NO"),
                                entry("address_line2", "varchar:YES"),
                                entry("city", "varchar:NO"),
                                entry("state", "varchar:NO"),
                                entry("postal_code", "varchar:NO"),
                                entry("country", "varchar:NO"),
                                entry("telegram_chat_id", "int8:YES"),
                                entry("notification_email_revision", "uuid:NO"),
                                entry("notification_telegram_revision", "uuid:NO"),
                                entry("profile_photo_object_key", "text:YES"),
                                entry("profile_photo_generation", "uuid:YES"),
                                entry("profile_photo_revision", "uuid:YES"),
                                entry("profile_photo_size", "int4:YES"),
                                entry("profile_photo_type", "text:YES"),
                                entry("profile_photo_updated_at", "timestamptz:YES"),
                                entry("nickname", "varchar:YES"),
                                entry("created_at", "timestamptz:NO"),
                                entry("updated_at", "timestamptz:NO")
                        )
                );
    }

    @Test
    void preferencesSchemaContainsOnlySupportedFields() {
        assertThat(columns("customer_preferences"))
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "customer_id", "uuid:NO",
                                "marketing_email_enabled", "bool:NO",
                                "non_critical_telegram_enabled", "bool:NO",
                                "created_at", "timestamptz:NO",
                                "updated_at", "timestamptz:NO"
                        )
                );
    }

    @Test
    void preferenceDefaultsAreNotSilentlyDefined() {
        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'customer_preferences'
                  AND column_name IN (
                      'marketing_email_enabled',
                      'non_critical_telegram_enabled'
                  )
                  AND column_default IS NULL
                """)
                .query(Long.class)
                .single()).isEqualTo(2L);
    }

    @Test
    void caseInsensitiveEmailIndexExists() {
        var expressions = jdbc.sql("""
            SELECT pg_get_expr(i.indexprs, i.indrelid)
            FROM pg_index i
            JOIN pg_class idx
                ON idx.oid = i.indexrelid
            JOIN pg_class tbl
                ON tbl.oid = i.indrelid
            JOIN pg_namespace ns
                ON ns.oid = tbl.relnamespace
            WHERE ns.nspname = 'public'
              AND tbl.relname = 'customer'
              AND idx.relname = 'uk_customer_email_lower'
              AND i.indisunique
              AND i.indisvalid
              AND i.indisready
              AND i.indnkeyatts = 1
              AND i.indnatts = 1
              AND i.indpred IS NULL
            """)
                .query(String.class)
                .list();

        assertThat(expressions)
                .as("A valid, unconditional unique customer email index must exist")
                .singleElement()
                .satisfies(expression ->
                        assertThat(expression).isIn(
                                "lower((email)::text)",
                                "lower(email::text)",
                                "lower(email)"
                        )
                );
    }

    @Test
    void provisionerPersistsCustomerAndPreferences() {
        UUID accountId = insertAccount(jdbc, "CUSTOMER");

        Instant before = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        UUID customerId = provisioner.provision(
                accountId,
                profile(
                        "  CUSTOMER@Example.com  ",
                        "9876543210"
                ),
                false,
                true
        );

        Instant after = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        assertThat(customerId).isNotNull();
        assertThat(customerId).isNotEqualTo(accountId);

        entityManager.clear();

        Customer customer = customerRepository
                .findById(customerId)
                .orElseThrow();

        CustomerPreferences preferences = preferencesRepository
                .findById(customerId)
                .orElseThrow();

        assertThat(customer.getUserAccountId())
                .isEqualTo(accountId);

        assertThat(customer.getEmail())
                .isEqualTo("customer@example.com");

        assertThat(customer.getPhoneNumber())
                .isEqualTo("9876543210");

        assertThat(customer.getFullName())
                .isEqualTo("Test Customer");

        assertThat(customer.getDateOfBirth())
                .isEqualTo(LocalDate.of(2000, 1, 1));

        assertThat(customer.getAddress().getCountry())
                .isEqualTo("IN");

        assertThat(customer.getAddress().getPostalCode())
                .isEqualTo("560001");

        assertThat(customer.getNickname()).isEqualTo("Test");
        assertThat(customer.getTelegramChatId()).isNull();
        assertThat(customer.getProfilePhotoObjectKey()).isNull();

        assertThat(customer.getCreatedAt())
                .isBetween(before, after);

        assertThat(customer.getUpdatedAt())
                .isEqualTo(customer.getCreatedAt());

        assertThat(preferences.getCustomerId())
                .isEqualTo(customerId);

        assertThat(preferences.getCustomer().getId())
                .isEqualTo(customerId);

        assertThat(preferences.isMarketingEmailEnabled())
                .isFalse();

        assertThat(preferences.isNonCriticalTelegramEnabled())
                .isTrue();

        assertThat(preferences.getCreatedAt())
                .isEqualTo(customer.getCreatedAt());

        assertThat(preferences.getUpdatedAt())
                .isEqualTo(customer.getCreatedAt());

        assertThat(customerIdentityService
                .findCustomerIdByUserAccountId(accountId))
                .contains(customerId);

        assertThat(customerIdentityService.existsByEmail(
                " CUSTOMER@EXAMPLE.COM "
        )).isTrue();

        assertThat(customerIdentityService.existsByPhoneNumber(
                "9876543210"
        )).isTrue();

        assertThat(customerIdentityService.existsByEmail(
                "missing@example.com"
        )).isFalse();

        assertThat(customerIdentityService.existsByPhoneNumber(
                "6123456789"
        )).isFalse();

        assertThat(customerIdentityService
                .findCustomerIdByUserAccountId(UUID.randomUUID()))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MANAGER", "ADMIN"})
    void applicationRejectsEmployeeAccounts(String role) {
        UUID accountId = insertAccount(jdbc, role);

        assertThatThrownBy(() -> provisioner.provision(
                accountId,
                profile("employee@example.com", "9876543210"),
                false,
                false
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CUSTOMER");
    }

    @Test
    void applicationRejectsUnknownUserAccount() {
        assertThatThrownBy(() -> provisioner.provision(
                UUID.randomUUID(),
                profile("customer@example.com", "9876543210"),
                false,
                false
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MANAGER", "ADMIN"})
    void databaseRejectsEmployeeRoleAssociation(String role) {
        UUID accountId = insertAccount(jdbc, role);

        assertIntegrityViolation(() -> insertCustomer(
                jdbc,
                accountId,
                "employee@example.com",
                "9876543210",
                null
        ));
    }

    @Test
    void databaseRejectsNonexistentUserAccount() {
        assertIntegrityViolation(() -> insertCustomer(
                jdbc,
                UUID.randomUUID(),
                "orphan@example.com",
                "9876543210",
                null
        ));
    }

    @Test
    void databaseRejectsNullUserAccount() {
        assertIntegrityViolation(() -> insertCustomer(
                jdbc,
                null,
                "orphan@example.com",
                "9876543210",
                null
        ));
    }

    @Test
    void databaseRejectsChangingLinkedCustomerRole() {
        UUID accountId = insertAccount(jdbc, "CUSTOMER");

        insertCustomer(
                jdbc, accountId,
                "customer@example.com", "9876543210", null
        );

        assertIntegrityViolation(() -> jdbc.sql("""
                UPDATE user_account
                SET role = 'MANAGER'
                WHERE id = :id
                """)
                .param("id", accountId)
                .update());
    }

    @Test
    void databaseRejectsDeletingReferencedUserAccount() {
        UUID accountId = insertAccount(jdbc, "CUSTOMER");

        insertCustomer(
                jdbc, accountId,
                "customer@example.com", "9876543210", null
        );

        assertIntegrityViolation(() -> jdbc.sql("""
                DELETE FROM user_account WHERE id = :id
                """)
                .param("id", accountId)
                .update());
    }

    enum UniqueField {
        USER_ACCOUNT,
        EMAIL,
        PHONE,
        TELEGRAM
    }

    @ParameterizedTest
    @EnumSource(UniqueField.class)
    void databaseEnforcesCustomerUniqueness(UniqueField field) {
        UUID firstAccount = insertAccount(jdbc, "CUSTOMER");
        UUID secondAccount = insertAccount(jdbc, "CUSTOMER");

        insertCustomer(
                jdbc, firstAccount,
                "first@example.com",
                "9876543210",
                100000001L
        );

        UUID accountId = field == UniqueField.USER_ACCOUNT
                ? firstAccount : secondAccount;

        String email = field == UniqueField.EMAIL
                ? "FIRST@EXAMPLE.COM" : "second@example.com";

        String phone = field == UniqueField.PHONE
                ? "9876543210" : "8765432109";

        Long telegram = field == UniqueField.TELEGRAM
                ? 100000001L : 100000002L;

        assertIntegrityViolation(() -> insertCustomer(
                jdbc, accountId, email, phone, telegram
        ));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "5123456789",
            "0123456789",
            "987654321",
            "98765432101",
            "9876543210 ",
            " 9876543210",
            "+919876543210",
            "98765-43210",
            "９８７６５４３２１０",
            "9١٢٣٤٥٦٧٨٩"
    })
    void databaseRejectsInvalidMobileNumbers(String phoneNumber) {
        UUID accountId = insertAccount(jdbc, "CUSTOMER");

        assertIntegrityViolation(() -> insertCustomer(
                jdbc,
                accountId,
                "customer@example.com",
                phoneNumber,
                null
        ));
    }

    @Test
    void permitsMultipleUnlinkedCustomersAndLoadsOptionalFields() {
        UUID firstId = insertCustomer(
                jdbc,
                insertAccount(jdbc, "CUSTOMER"),
                "first@example.com",
                "9876543210",
                null
        );

        UUID secondId = insertCustomer(
                jdbc,
                insertAccount(jdbc, "CUSTOMER"),
                "second@example.com",
                "8765432109",
                null
        );

        assertThat(customerRepository.findById(firstId)
                .orElseThrow().getTelegramChatId()).isNull();

        assertThat(customerRepository.findById(secondId)
                .orElseThrow().getTelegramChatId()).isNull();

        jdbc.sql("""
                UPDATE customer
                SET telegram_chat_id = 100000003,
                    profile_photo_object_key =
                        'profile-photos/test.png',
                    nickname = 'Display Name',
                    address_line2 = 'Apartment 2'
                WHERE id = :id
                """)
                .param("id", firstId)
                .update();

        entityManager.clear();

        Customer updated = customerRepository
                .findById(firstId)
                .orElseThrow();

        assertThat(updated.getId()).isEqualTo(firstId);
        assertThat(updated.getTelegramChatId())
                .isEqualTo(100000003L);

        assertThat(updated.getProfilePhotoObjectKey())
                .isEqualTo("profile-photos/test.png");

        assertThat(updated.getNickname())
                .isEqualTo("Display Name");

        assertThat(updated.getAddress().getLine2())
                .isEqualTo("Apartment 2");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "id",
            "user_account_id",
            "full_name",
            "date_of_birth",
            "email",
            "phone_number",
            "address_line1",
            "city",
            "state",
            "postal_code",
            "country",
            "created_at",
            "updated_at"
    })
    void databaseRejectsNullRequiredCustomerFields(String column) {
        UUID customerId = createRawCustomer();

        assertIntegrityViolation(() -> jdbc.sql(
                        "UPDATE customer SET " + column
                                + " = NULL WHERE id = :id"
                )
                .param("id", customerId)
                .update());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "full_name = ' '",
            "email = 'invalid-email'",
            "address_line1 = ' '",
            "city = ' '",
            "country = '1N'",
            "nickname = ' '",
            "profile_photo_object_key = ' '",
            "date_of_birth = DATE '2099-01-01'",
            "date_of_birth = 'infinity'::DATE",
            "updated_at = created_at - INTERVAL '1 second'",
            "updated_at = 'infinity'::TIMESTAMPTZ"
    })
    void databaseRejectsInvalidProfileAndTimestampValues(
            String assignment
    ) {
        UUID customerId = createRawCustomer();

        assertIntegrityViolation(() -> jdbc.sql(
                        "UPDATE customer SET " + assignment
                                + " WHERE id = :id"
                )
                .param("id", customerId)
                .update());
    }

    @Test
    void databaseRejectsOrphanPreferences() {
        assertIntegrityViolation(() -> insertPreferences(
                jdbc, UUID.randomUUID(), false, false
        ));
    }

    @Test
    void databaseRejectsSecondPreferencesRecordForCustomer() {
        UUID customerId = createRawCustomer();

        insertPreferences(jdbc, customerId, false, true);

        assertIntegrityViolation(() -> insertPreferences(
                jdbc, customerId, true, false
        ));
    }

    @Test
    void databaseRejectsDeletingCustomerReferencedByPreferences() {
        UUID customerId = createRawCustomer();

        insertPreferences(jdbc, customerId, false, true);

        assertIntegrityViolation(() -> jdbc.sql("""
                DELETE FROM customer WHERE id = :id
                """)
                .param("id", customerId)
                .update());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "marketing_email_enabled",
            "non_critical_telegram_enabled",
            "created_at",
            "updated_at"
    })
    void databaseRejectsNullPreferenceFields(String column) {
        UUID customerId = createRawCustomer();

        insertPreferences(jdbc, customerId, false, true);

        assertIntegrityViolation(() -> jdbc.sql(
                        "UPDATE customer_preferences SET " + column
                                + " = NULL WHERE customer_id = :id"
                )
                .param("id", customerId)
                .update());
    }

    @Test
    void databaseRejectsInvalidPreferencesTimestampOrder() {
        UUID customerId = createRawCustomer();

        insertPreferences(jdbc, customerId, false, true);

        assertIntegrityViolation(() -> jdbc.sql("""
                UPDATE customer_preferences
                SET updated_at =
                    created_at - INTERVAL '1 second'
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .update());
    }

    private UUID createRawCustomer() {
        return insertCustomer(
                jdbc,
                insertAccount(jdbc, "CUSTOMER"),
                "customer@example.com",
                "9876543210",
                null
        );
    }

    private Map<String, String> columns(String tableName) {
        return jdbc.sql("""
                SELECT column_name, udt_name, is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = :tableName
                """)
                .param("tableName", tableName)
                .query((rs, rowNum) -> entry(
                        rs.getString("column_name"),
                        rs.getString("udt_name")
                                + ":" + rs.getString("is_nullable")
                ))
                .list()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue
                ));
    }

    private static void assertIntegrityViolation(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
