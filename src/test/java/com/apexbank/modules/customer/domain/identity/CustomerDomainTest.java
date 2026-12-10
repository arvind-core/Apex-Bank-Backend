package com.apexbank.modules.customer.domain.identity;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.domain.preferences.CustomerPreferences;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomerDomainTest {

    private static final Instant NOW =
            Instant.parse("2026-12-06T10:00:00Z");

    private static final LocalDate DATE_OF_BIRTH =
            LocalDate.of(2000, 1, 1);

    private static final UUID USER_ACCOUNT_ID =
            UUID.randomUUID();

    @Test
    void createsCustomerWithNormalizedProfileAndTimestamps() {
        Customer customer = Customer.create(
                USER_ACCOUNT_ID,
                "  Test Customer  ",
                DATE_OF_BIRTH,
                "  CUSTOMER@Example.com  ",
                "9876543210",
                address(),
                "  Test  ",
                NOW
        );

        assertThat(customer.getId()).isNull();
        assertThat(customer.getUserAccountId())
                .isEqualTo(USER_ACCOUNT_ID);

        assertThat(customer.getFullName())
                .isEqualTo("Test Customer");

        assertThat(customer.getDateOfBirth())
                .isEqualTo(DATE_OF_BIRTH);

        assertThat(customer.getEmail())
                .isEqualTo("customer@example.com");

        assertThat(customer.getPhoneNumber())
                .isEqualTo("9876543210");

        assertThat(customer.getNickname())
                .isEqualTo("Test");

        assertThat(customer.getTelegramChatId()).isNull();
        assertThat(customer.getProfilePhotoObjectKey()).isNull();

        assertThat(customer.getCreatedAt()).isEqualTo(NOW);
        assertThat(customer.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void normalizesStructuredAddress() {
        CustomerAddress address = address();

        assertThat(address.getLine1()).isEqualTo("Example Road");
        assertThat(address.getLine2()).isNull();
        assertThat(address.getCity()).isEqualTo("Bengaluru");
        assertThat(address.getState()).isEqualTo("Karnataka");
        assertThat(address.getPostalCode()).isEqualTo("560001");
        assertThat(address.getCountry()).isEqualTo("IN");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "6123456789",
            "7123456789",
            "8123456789",
            "9123456789"
    })
    void acceptsAllSupportedMobilePrefixes(String phoneNumber) {
        assertThat(Customer.validatePhoneNumber(phoneNumber))
                .isEqualTo(phoneNumber);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "5123456789",
            "0123456789",
            "987654321",
            "98765432101",
            "+919876543210",
            " 9876543210",
            "9876543210 ",
            "98765-43210",
            "9abcdefgh1",
            "९८७६५४३२१०",
            "９８７６５４３２１０",
            "9١٢٣٤٥٦٧٨٩"
    })
    void rejectsInvalidMobileNumbers(String phoneNumber) {
        assertThatThrownBy(() ->
                Customer.validatePhoneNumber(phoneNumber)
        ).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("phoneNumber");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "invalid-email",
            "@example.com",
            "customer@",
            "customer@@example.com",
            "customer name@example.com",
            "customer\n@example.com"
    })
    void rejectsStructurallyInvalidEmails(String email) {
        assertThatThrownBy(() ->
                Customer.normalizeEmail(email)
        ).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("email");
    }

    @Test
    void rejectsFutureDateOfBirth() {
        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                "Test Customer",
                LocalDate.of(2026, 12, 7),
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dateOfBirth");
    }

    @Test
    void rejectsMissingUserAccountIdentifier() {
        assertThatThrownBy(() -> Customer.create(
                null,
                "Test Customer",
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        )).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("userAccountId");
    }

    @Test
    void rejectsBlankAndOversizedFullNames() {
        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                " ",
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fullName");

        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                "A".repeat(151),
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fullName");
    }

    @Test
    void rejectsMissingRequiredProfileValues() {
        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                "Test Customer",
                null,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        )).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("dateOfBirth");

        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                "Test Customer",
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                null,
                null,
                NOW
        )).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("address");

        assertThatThrownBy(() -> Customer.create(
                USER_ACCOUNT_ID,
                "Test Customer",
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                null
        )).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("now");
    }

    @Test
    void rejectsInvalidAddressValues() {
        assertThatThrownBy(() -> CustomerAddress.create(
                " ",
                null,
                "Bengaluru",
                "Karnataka",
                "560001",
                "IN"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("address.line1");

        assertThatThrownBy(() -> CustomerAddress.create(
                "Example Road",
                null,
                "Bengaluru",
                "Karnataka",
                "560001",
                "IND"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("country");
    }

    @Test
    void permitsAbsentOptionalNickname() {
        assertThat(customer().getNickname()).isNull();
    }

    @Test
    void nicknameChangeUpdatesTheTimestampAndEquivalentChangesLeaveItAlone() {
        Customer customer = customer();
        Instant changedAt = NOW.plusSeconds(1);

        customer.changeNickname("  Display Name  ", changedAt);
        assertThat(customer.getNickname()).isEqualTo("Display Name");
        assertThat(customer.getUpdatedAt()).isEqualTo(changedAt);

        customer.changeNickname("Display Name", changedAt.plusSeconds(1));
        assertThat(customer.getUpdatedAt()).isEqualTo(changedAt);

        customer.changeNickname(null, changedAt.plusSeconds(2));
        assertThat(customer.getNickname()).isNull();
        assertThat(customer.getUpdatedAt()).isEqualTo(changedAt.plusSeconds(2));
    }

    @Test
    void invalidNicknameLeavesTheValueAndTimestampIntact() {
        Customer customer = customer();
        customer.changeNickname("Existing", NOW);

        assertThatThrownBy(() -> customer.changeNickname("A".repeat(151), NOW.plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(customer.getNickname()).isEqualTo("Existing");
        assertThat(customer.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void preferencesPreserveExplicitValues() {
        Customer customer = customer();

        CustomerPreferences first =
                CustomerPreferences.create(
                        customer, false, true, NOW
                );

        CustomerPreferences second =
                CustomerPreferences.create(
                        customer, true, false, NOW
                );

        assertThat(first.getCustomer()).isSameAs(customer);
        assertThat(first.getCustomerId()).isNull();

        assertThat(first.isMarketingEmailEnabled()).isFalse();
        assertThat(first.isNonCriticalTelegramEnabled()).isTrue();

        assertThat(second.isMarketingEmailEnabled()).isTrue();
        assertThat(second.isNonCriticalTelegramEnabled()).isFalse();

        assertThat(first.getCreatedAt()).isEqualTo(NOW);
        assertThat(first.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    void preferenceUpdatesAdvanceTimestampOnlyWhenValuesChange() {
        var preferences = CustomerPreferences.create(customer(), false, true, NOW);
        Instant changedAt = NOW.plusSeconds(1);

        preferences.update(true, false, changedAt);
        assertThat(preferences.isMarketingEmailEnabled()).isTrue();
        assertThat(preferences.isNonCriticalTelegramEnabled()).isFalse();
        assertThat(preferences.getCreatedAt()).isEqualTo(NOW);
        assertThat(preferences.getUpdatedAt()).isEqualTo(changedAt);

        preferences.update(true, false, changedAt.plusSeconds(1));
        assertThat(preferences.getUpdatedAt()).isEqualTo(changedAt);
    }

    @Test
    void rejectsInvalidPreferencesConstruction() {
        assertThatThrownBy(() ->
                CustomerPreferences.create(
                        null, false, false, NOW
                )
        ).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("customer");

        assertThatThrownBy(() ->
                CustomerPreferences.create(
                        customer(), false, false, null
                )
        ).isInstanceOf(NullPointerException.class)
                .hasMessageContaining("now");

        assertThatThrownBy(() ->
                CustomerPreferences.create(
                        customer(),
                        false,
                        false,
                        NOW.minusSeconds(1)
                )
        ).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("predate");
    }

    @ParameterizedTest
    @EnumSource(
            value = UserRole.class,
            names = {"MANAGER", "ADMIN"}
    )
    void authenticationDomainRejectsEmployeeRoles(UserRole role) {
        UserAccount account = UserAccount.create(
                "employee.test", "hash", role, NOW
        );

        assertThatThrownBy(account::requireCustomerAccountId)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CUSTOMER");
    }

    @Test
    void authenticationDomainRejectsUnpersistedCustomerAccount() {
        UserAccount account = UserAccount.create(
                "customer.test", "hash", UserRole.CUSTOMER, NOW
        );

        assertThatThrownBy(account::requireCustomerAccountId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("persisted");
    }

    private static Customer customer() {
        return Customer.create(
                USER_ACCOUNT_ID,
                "Test Customer",
                DATE_OF_BIRTH,
                "customer@example.com",
                "9876543210",
                address(),
                null,
                NOW
        );
    }

    private static CustomerAddress address() {
        return CustomerAddress.create(
                "  Example Road  ",
                null,
                " Bengaluru ",
                " Karnataka ",
                "560001",
                "in"
        );
    }
}