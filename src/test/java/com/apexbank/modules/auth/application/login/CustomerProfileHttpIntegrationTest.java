package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = {
        "apexbank.customer.profile.http-enabled=true",
        "server.forward-headers-strategy=none"
})
class CustomerProfileHttpIntegrationTest extends LoginCompletionFixture {
    private static final String PATH = "/api/v1/customers/me";

    @Autowired MockMvc mvc;
    @Autowired TokenOperations tokens;
    @MockitoSpyBean EmployeeRepository employeeLookup;

    @Test
    void returnsOnlyTheBearerOwnersProfileAndRepresentsTelegramLinkage() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        var other = create(UserRole.CUSTOMER);
        UUID ownerCustomerId = customers.findCustomerIdByUserAccountId(owner.id()).orElseThrow();
        UUID otherCustomerId = customers.findCustomerIdByUserAccountId(other.id()).orElseThrow();
        jdbc.sql("""
                UPDATE customer SET nickname = 'Apex Nickname', address_line2 = 'Unit 2',
                                    telegram_chat_id = 743890123
                WHERE user_account_id = :owner
                """).param("owner", owner.id()).update();

        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + access(owner.id(), UserRole.CUSTOMER))
                        .queryParam("customerId", otherCustomerId.toString())
                        .queryParam("userId", other.id().toString()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.customerId").value(ownerCustomerId.toString()))
                .andExpect(jsonPath("$.userId").value(owner.loginId()))
                .andExpect(jsonPath("$.email").value(owner.email()))
                .andExpect(jsonPath("$.address.line2").value("Unit 2"))
                .andExpect(jsonPath("$.nickname").value("Apex Nickname"))
                .andExpect(jsonPath("$.telegram.linked").value(true))
                .andExpect(jsonPath("$.profilePhoto.available").value(false))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("743890123", owner.id().toString(), otherCustomerId.toString(), other.email()));

        profile(access(other.id(), UserRole.CUSTOMER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").value(otherCustomerId.toString()))
                .andExpect(jsonPath("$.telegram.linked").value(false));
    }

    @Test
    void rejectsMissingInvalidAndExpiredCredentials() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
        profile("invalid.jwt.value").andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner.id(), UserRole.CUSTOMER);
        clock.advance(300);
        profile(bearer).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"MANAGER", "ADMIN"})
    void rejectsEmployees(UserRole role) throws Exception {
        var employee = create(role);
        profile(access(employee.id(), role)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    void rejectsAStaleCustomerRole() throws Exception {
        var manager = create(UserRole.MANAGER);
        assertIneligible(access(manager.id(), UserRole.CUSTOMER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "INACTIVE"})
    void rejectsIneligibleAccountStatus(String state) throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String bearer = access(owner.id(), UserRole.CUSTOMER);
        jdbc.sql("UPDATE user_account SET status = :status WHERE id = :owner")
                .param("status", state).param("owner", owner.id()).update();
        assertIneligible(bearer);
    }

    @Test
    void rejectsMissingAccountAndMissingCustomerAssociation() throws Exception {
        assertIneligible(access(UUID.randomUUID(), UserRole.CUSTOMER));

        var owner = create(UserRole.CUSTOMER);
        UUID customerId = customers.findCustomerIdByUserAccountId(owner.id()).orElseThrow();
        jdbc.sql("DELETE FROM customer_preferences WHERE customer_id = :customer")
                .param("customer", customerId).update();
        jdbc.sql("DELETE FROM customer WHERE id = :customer").param("customer", customerId).update();
        assertIneligible(access(owner.id(), UserRole.CUSTOMER));
    }

    @Test
    void rejectsAnInconsistentCustomerAndEmployeeAssociation() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO employee (id, user_account_id, user_account_role, employee_number, full_name, email, status,
                                      created_at, updated_at)
                VALUES (:id, :owner, 'MANAGER', 'PROFILE-TEST', 'Test Employee', :email, 'ACTIVE', now(), now())
                """).param("id", UUID.randomUUID()).param("owner", owner.id())
                .param("email", owner.email()).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_employee_user_account_role");
        doReturn(Optional.of(mock(Employee.class))).when(employeeLookup).findByUserAccountId(owner.id());
        assertIneligible(access(owner.id(), UserRole.CUSTOMER));
    }

    @Test
    void rejectsUnsupportedCustomPhotoStateWithoutExposingItsReference() throws Exception {
        var owner = create(UserRole.CUSTOMER);
        String reference = "profile-photos/test-only-reference";
        jdbc.sql("UPDATE customer SET profile_photo_object_key = :reference WHERE user_account_id = :owner")
                .param("reference", reference).param("owner", owner.id()).update();

        profile(access(owner.id(), UserRole.CUSTOMER)).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain(reference, owner.email(), "profilePhoto"));
    }

    private void assertIneligible(String bearer) throws Exception {
        profile(bearer).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));
    }

    private ResultActions profile(String bearer) throws Exception {
        return mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer));
    }

    private String access(UUID owner, UserRole role) {
        return tokens.issueAccessToken(owner, role).tokenValue();
    }
}
