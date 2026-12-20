package com.apexbank.modules.organization.api.query;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers;
import com.apexbank.modules.organization.application.query.ReadManagerDashboard;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "apexbank.auth.jwt.enabled=true", "server.forward-headers-strategy=none",
        "apexbank.organization.http-enabled=true", "apexbank.organization.branch-creation-retention=PT3H",
        "apexbank.finance.central-ledger.http-enabled=true", "apexbank.finance.central-ledger.injection-retention=PT3H"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class OrganizationReadIntegrationTest {
    private static final String BRANCHES = "/api/v1/admin/branches";
    private static final String MANAGERS = "/api/v1/admin/managers";
    private static final String ASSIGNED = "/api/v1/manager/branches";

    @Autowired private MockMvc http;
    @Autowired private JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private TokenOperations tokens;
    @Autowired private JsonMapper json;
    @Autowired private ManagerBranchAccess access;
    @Autowired private ReadManagerCustomers customerReads;
    @Autowired private ReadManagerDashboard dashboard;

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        String access = key();
        String refresh = key();
        registry.add("apexbank.auth.jwt.access-signing-key", () -> access);
        registry.add("apexbank.auth.jwt.refresh-signing-key", () -> refresh);
    }

    @BeforeEach
    void policies() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    manager_deactivation_grace_days, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5.01, 15, now(), now()) ON CONFLICT (id) DO NOTHING
                """).update();
    }

    @Test
    void branchReadsReportCanonicalPositionsAndPaginateWithStableSorting() throws Exception {
        var admin = adminWithFunds();
        var manager = staff(UserRole.MANAGER, "Read Model Manager");
        String prefix = code();
        UUID first = createBranch(admin, manager, prefix + "A", "Zebra");
        UUID second = createBranch(admin, manager, prefix + "B", "Alpine");
        read(admin, get(BRANCHES).param("q", prefix.toLowerCase(Locale.ROOT)).param("status", "ACTIVE")
                .param("pageSize", "1").param("sort", "name,asc"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items[0].branchId").value(second.toString()))
                .andExpect(jsonPath("$.items[0].branchFunds").value(5.01))
                .andExpect(jsonPath("$.items[0].customerDepositPosition").value(0.0))
                .andExpect(jsonPath("$.items[0].currentManager.managerId").value(manager.employeeId().toString()))
                .andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.totalPages").value(2));
        read(admin, get(BRANCHES).param("q", prefix).param("pageSize", "1").param("page", "1").param("sort", "name,asc"))
                .andExpect(jsonPath("$.items[0].branchId").value(first.toString()));
        read(admin, get(BRANCHES).param("q", prefix).param("page", "2147483647"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        read(admin, get(BRANCHES).param("q", prefix).param("status", "CLOSED"))
                .andExpect(jsonPath("$.totalElements").value(0));
        read(admin, get(BRANCHES).param("q", "alpINE")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].branchId").value(second.toString()));
        read(admin, get(BRANCHES + "/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.location.address").value("10 Test Road"))
                .andExpect(jsonPath("$.createdAt").isString()).andExpect(jsonPath("$.financialPositionAt").isString())
                .andExpect(jsonPath("$.currentManager.email").doesNotExist());
        read(admin, get(BRANCHES + "/" + first + "/manager")).andExpect(status().isOk())
                .andExpect(jsonPath("$.currentManager.fullName").value("Read Model Manager"));
        read(admin, get(BRANCHES + "/" + UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void patchUpdatesOnlySuppliedFieldsAndAuditsTheMaterialChangeOnce() throws Exception {
        var admin = adminWithFunds();
        var manager = staff(UserRole.MANAGER, "Profile Manager");
        String code = code();
        UUID branch = createBranch(admin, manager, code, "Original");
        String path = BRANCHES + "/" + branch;
        int postedBefore = ledgerEntries(branch);
        read(admin, patch(path).contentType(MediaType.APPLICATION_JSON).content("""
                {"location":{"address":" 20 Example Street "}}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Original"))
                .andExpect(jsonPath("$.location.address").value("20 Example Street"))
                .andExpect(jsonPath("$.branchCode").value(code))
                .andExpect(jsonPath("$.currentManager.managerId").value(manager.employeeId().toString()));
        String changed = read(admin, patch(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"New Name\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.location.address").value("20 Example Street"))
                .andReturn().getResponse().getContentAsString();
        var noOp = read(admin, patch(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"  New Name  \"}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(noOp).isEqualTo(changed);
        assertThat(ledgerEntries(branch)).isEqualTo(postedBefore);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE branch_id = :id AND action = 'BRANCH_DETAILS_UPDATED'
                """).param("id", branch).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE user_account_id = :actor AND branch_id = :id
                    AND action = 'BRANCH_DETAILS_UPDATED'
                    AND old_state ->> 'branchAddress' = '10 Test Road'
                    AND new_state ->> 'branchAddress' = '20 Example Street'
                """).param("actor", admin.accountId()).param("id", branch).query(Long.class).single()).isEqualTo(1);
        read(admin, get(path + "/manager-assignments")).andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void auditFailureRollsBackBranchDetails() throws Exception {
        var admin = adminWithFunds();
        UUID branch = createBranch(admin, staff(UserRole.MANAGER, "Audit"), code(), "Original Audit Name");
        jdbc.sql("""
                CREATE FUNCTION reject_branch_details_audit_fixture() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Branch audit fixture' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_branch_details_audit_fixture BEFORE INSERT ON audit_log
                    FOR EACH ROW WHEN (NEW.action = 'BRANCH_DETAILS_UPDATED')
                    EXECUTE FUNCTION reject_branch_details_audit_fixture()
                    """).update();
            read(admin, patch(BRANCHES + "/" + branch).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"Rejected Update\"}")).andExpect(status().isInternalServerError());
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS reject_branch_details_audit_fixture ON audit_log").update();
            jdbc.sql("DROP FUNCTION reject_branch_details_audit_fixture()").update();
        }
        read(admin, get(BRANCHES + "/" + branch)).andExpect(jsonPath("$.name").value("Original Audit Name"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "[]", "{\"name\":null}", "{\"name\":\" \"}", "{\"location\":null}",
            "{\"location\":{}}", "{\"location\":{\"address\":8}}", "{\"location\":{\"address\":\"x\",\"state\":\"MP\"}}",
            "{\"name\":\"first\",\"name\":\"second\"}", "{\"location\":{\"address\":\"a\",\"address\":\"b\"}}",
            "{\"name\":\"x\"} {}", "{\"branchCode\":\"BR002\"}", "{\"status\":\"CLOSED\"}",
            "{\"managerId\":\"forbidden\"}", "{\"branchFunds\":1}", "{\"customerDepositPosition\":1}",
            "{\"branchId\":\"forbidden\"}", "{\"createdAt\":\"forbidden\"}", "{\"fundingAccountId\":\"forbidden\"}"
    })
    void rejectsForbiddenMalformedAndAmbiguousPatches(String body) throws Exception {
        var admin = staff(UserRole.ADMIN, "Validation");
        read(admin, patch(BRANCHES + "/" + UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void managerReadsAreRoleFilteredAndSeparateLifecycleFromAccountSecurity() throws Exception {
        var admin = adminWithFunds();
        String tag = code();
        var assigned = staff(UserRole.MANAGER, tag + " Assigned");
        var unassigned = staff(UserRole.MANAGER, tag + " Unassigned");
        var otherAdmin = staff(UserRole.ADMIN, tag + " Admin");
        UUID first = createBranch(admin, assigned, code(), "First");
        createBranch(admin, assigned, code(), "Second");
        jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id").param("id", assigned.accountId()).update();
        read(admin, get(MANAGERS).param("q", tag).param("status", "ACTIVE").param("assignment", "ASSIGNED")
                .param("sort", "fullName,desc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].managerId").value(assigned.employeeId().toString()))
                .andExpect(jsonPath("$.items[0].assignmentCount").value(2))
                .andExpect(jsonPath("$.items[0].employeeStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].accountStatus").value("LOCKED"))
                .andExpect(jsonPath("$.items[0].email").doesNotExist());
        read(admin, get(MANAGERS).param("q", tag).param("assignment", "UNASSIGNED"))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].managerId").value(unassigned.employeeId().toString()));
        var detail = read(admin, get(MANAGERS + "/" + assigned.employeeId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(assigned.loginId())).andExpect(jsonPath("$.email").value(assigned.email()))
                .andExpect(jsonPath("$.currentBranches.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        assertThat(detail).doesNotContain(assigned.accountId().toString(), "test-only-hash", "password", "phone", "Revision");
        read(admin, get(MANAGERS + "/" + otherAdmin.employeeId())).andExpect(status().isNotFound());
        read(admin, get(MANAGERS + "/" + unassigned.employeeId() + "/branches")).andExpect(jsonPath("$.totalElements").value(0));
        read(admin, get(MANAGERS + "/" + assigned.employeeId() + "/branches").param("status", "ACTIVE"))
                .andExpect(jsonPath("$.totalElements").value(2));
        read(admin, get(BRANCHES + "/" + first + "/manager"))
                .andExpect(jsonPath("$.currentManager.managerId").value(assigned.employeeId().toString()));
        read(assigned, get(ASSIGNED)).andExpect(status().isUnauthorized());
    }

    @Test
    void historyAndActiveSelectionFollowReplacementImmediately() throws Exception {
        var admin = adminWithFunds();
        var old = staff(UserRole.MANAGER, "Outgoing");
        var incoming = staff(UserRole.MANAGER, "Incoming");
        UUID replaced = createBranch(admin, old, code(), "Replaced");
        UUID remaining = createBranch(admin, old, code(), "Remaining");
        read(old, get(ASSIGNED)).andExpect(jsonPath("$.branches.length()").value(2));
        replace(admin, replaced, incoming);
        read(old, get(ASSIGNED)).andExpect(jsonPath("$.branches.length()").value(1))
                .andExpect(jsonPath("$.branches[0].branchId").value(remaining.toString()));
        read(incoming, get(ASSIGNED)).andExpect(jsonPath("$.branches[0].branchId").value(replaced.toString()))
                .andExpect(jsonPath("$.branches[0].branchFunds").doesNotExist());
        read(admin, get(BRANCHES + "/" + replaced + "/manager"))
                .andExpect(jsonPath("$.currentManager.managerId").value(incoming.employeeId().toString()));
        read(admin, get(BRANCHES + "/" + replaced + "/manager-assignments").param("pageSize", "1"))
                .andExpect(jsonPath("$.items[0].status").value("ACTIVE")).andExpect(jsonPath("$.totalPages").value(2));
        read(admin, get(BRANCHES + "/" + replaced + "/manager-assignments")
                .param("status", "ENDED").param("sort", "endedAt,desc"))
                .andExpect(jsonPath("$.items[0].manager.managerId").value(old.employeeId().toString()))
                .andExpect(jsonPath("$.items[0].endedAt").isString());
        read(admin, get(MANAGERS + "/" + old.employeeId() + "/branches").param("status", "ENDED"))
                .andExpect(jsonPath("$.items[0].branch.branchId").value(replaced.toString()));
        assertThatThrownBy(() -> authorizeRead(old, replaced)).isInstanceOf(ApexBankException.class);
        authorizeRead(incoming, replaced);
        assertThatThrownBy(() -> authorizeRead(incoming, remaining)).isInstanceOf(ApexBankException.class);
    }

    @Test
    void closedBranchesAppearInAdminHistoryAndAreExcludedFromManagerSelection() throws Exception {
        var admin = adminWithFunds();
        var manager = staff(UserRole.MANAGER, "Closed Branch Former Manager");
        String code = code();
        UUID branch = createBranch(admin, manager, code, "Closed Fixture");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.sql("""
                    UPDATE branch_manager_assignment SET status = 'ENDED', ended_at = assigned_at
                    WHERE branch_id = :id AND status = 'ACTIVE'
                    """).param("id", branch).update();
            jdbc.sql("UPDATE branch SET status = 'CLOSED', current_manager_id = NULL WHERE id = :id")
                    .param("id", branch).update();
        });
        read(admin, get(BRANCHES).param("q", code).param("status", "CLOSED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].status").value("CLOSED"));
        read(admin, get(BRANCHES + "/" + branch + "/manager")).andExpect(status().isOk())
                .andExpect(jsonPath("$.currentManager").value(org.hamcrest.Matchers.nullValue()));
        read(admin, get(MANAGERS + "/" + manager.employeeId() + "/branches").param("status", "ENDED"))
                .andExpect(jsonPath("$.items[0].branch.status").value("CLOSED"));
        read(manager, get(ASSIGNED)).andExpect(status().isOk()).andExpect(jsonPath("$.branches").isEmpty());
    }

    @Test
    void branchReadAuthorizationKeepsOneSnapshotWhileReplacementCommits() throws Exception {
        var admin = adminWithFunds();
        var old = staff(UserRole.MANAGER, "Snapshot old");
        var incoming = staff(UserRole.MANAGER, "Snapshot new");
        UUID branch = createBranch(admin, old, code(), "Snapshot");
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var reader = pool.submit(() -> readTransaction().executeWithoutResult(tx -> {
                access.requireAuthorizedBranch(old.principal(), branch);
                checked.countDown();
                await(committed);
                assertThat(jdbc.sql("SHOW transaction_read_only").query(String.class).single()).isEqualTo("on");
                assertThat(dashboard.dashboard(old.principal(), branch).branch().branchId()).isEqualTo(branch);
                assertThat(customerReads.list(old.principal(), branch, null, new PageRequest(0, 20, true))
                        .totalElements()).isZero();
            }));
            try {
                await(checked);
                replace(admin, branch, incoming);
            } finally {
                committed.countDown();
            }
            reader.get(15, TimeUnit.SECONDS);
        }
        assertThatThrownBy(() -> authorizeRead(old, branch)).isInstanceOf(ApexBankException.class);
        assertThatThrownBy(() -> dashboard.dashboard(old.principal(), branch)).isInstanceOf(ApexBankException.class);
        assertThat(dashboard.dashboard(incoming.principal(), branch).branch().branchId()).isEqualTo(branch);
        authorizeRead(incoming, branch);
    }

    @Test
    void rejectsIneligibleRolesAndMalformedOrRepeatedQueryFields() throws Exception {
        var admin = staff(UserRole.ADMIN, "Admin");
        var manager = staff(UserRole.MANAGER, "Manager");
        var customer = staff(UserRole.CUSTOMER, "Customer");
        http.perform(get(BRANCHES)).andExpect(status().isUnauthorized());
        http.perform(get(ASSIGNED)).andExpect(status().isUnauthorized());
        read(manager, get(MANAGERS)).andExpect(status().isForbidden());
        read(admin, get(ASSIGNED)).andExpect(status().isForbidden());
        read(customer, get(ASSIGNED)).andExpect(status().isForbidden());
        read(manager, get(ASSIGNED)).andExpect(status().isOk()).andExpect(jsonPath("$.branches").isEmpty());
        read(manager, get(ASSIGNED).param("managerId", manager.employeeId().toString())).andExpect(status().isBadRequest());
        read(admin, get(BRANCHES).param("page", "0", "1")).andExpect(status().isBadRequest());
        read(admin, get(MANAGERS).param("status", "ACTIVE", "INACTIVE")).andExpect(status().isBadRequest());
        read(admin, get(BRANCHES).param("sort", "name,asc;SELECT")).andExpect(status().isBadRequest());
        read(admin, get(BRANCHES).param("pageSize", "101")).andExpect(status().isBadRequest());
        read(admin, get(MANAGERS).param("assignment", "ACTIVE")).andExpect(status().isBadRequest());
        read(admin, get(MANAGERS).param("passwordHash", "anything")).andExpect(status().isBadRequest());
        read(admin, get(BRANCHES + "/1-2-3-4-5")).andExpect(status().isBadRequest());
        jdbc.sql("""
                UPDATE employee SET status = 'DEACTIVATION_SCHEDULED', deactivation_scheduled_at = now() - interval '1 day'
                WHERE id = :id
                """).param("id", manager.employeeId()).update();
        read(manager, get(ASSIGNED)).andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE', deactivation_scheduled_at = NULL WHERE id = :id")
                .param("id", manager.employeeId()).update();
        read(manager, get(ASSIGNED)).andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE id = :id").param("id", admin.employeeId()).update();
        read(admin, get(BRANCHES)).andExpect(status().isUnauthorized());
    }

    private void authorizeRead(Identity manager, UUID branch) {
        readTransaction().executeWithoutResult(tx -> access.requireAuthorizedBranch(manager.principal(), branch));
    }

    private TransactionTemplate readTransaction() {
        var template = new TransactionTemplate(transactions);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        template.setReadOnly(true);
        return template;
    }

    private Identity adminWithFunds() throws Exception {
        var admin = staff(UserRole.ADMIN, "Funding Admin");
        read(admin, post("/api/v1/admin/ledger/central/injections").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .content("{\"amount\":20,\"reason\":\"Read fixtures\"}")).andExpect(status().isCreated());
        return admin;
    }

    private UUID createBranch(Identity admin, Identity manager, String code, String name) throws Exception {
        String result = read(admin, post(BRANCHES).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .content(json.writeValueAsString(Map.of("branchCode", code, "name", name,
                        "location", Map.of("address", "10 Test Road"), "managerId", manager.employeeId()))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(json.readTree(result).path("branchId").stringValue());
    }

    private void replace(Identity admin, UUID branch, Identity successor) throws Exception {
        read(admin, post(BRANCHES + "/" + branch + "/manager").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("managerId", successor.employeeId(), "reason", "Staffing"))))
                .andExpect(status().isOk());
    }

    private int ledgerEntries(UUID branch) {
        return jdbc.sql("""
                SELECT count(*) FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
                WHERE a.branch_id = :id
                """).param("id", branch).query(Integer.class).single();
    }

    private Identity staff(UserRole role, String name) {
        return new TransactionTemplate(transactions).execute(tx -> {
            String label = UUID.randomUUID().toString().substring(0, 24);
            var account = UserAccount.create("test-" + label, "test-only-hash", role, Instant.now());
            entities.persist(account);
            if (role == UserRole.CUSTOMER) {
                return new Identity(account.getId(), null, role, account.getLoginId(), null);
            }
            var employee = Employee.create(account, label, name, label + "@example.test", Instant.now());
            entities.persist(employee);
            return new Identity(account.getId(), employee.getId(), role, account.getLoginId(), employee.getEmail());
        });
    }

    private ResultActions read(Identity identity, MockHttpServletRequestBuilder request) throws Exception {
        return http.perform(request.header(HttpHeaders.AUTHORIZATION,
                "Bearer " + tokens.issueAccessToken(identity.accountId(), identity.role()).tokenValue()));
    }

    private static String code() {
        return "Q-" + UUID.randomUUID().toString().substring(0, 18).toUpperCase(Locale.ROOT);
    }

    private static String key() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private record Identity(UUID accountId, UUID employeeId, UserRole role, String loginId, String email) {
        AuthenticatedIdentity principal() {
            return new Principal(accountId, role.name());
        }
    }

    private record Principal(UUID userId, String role) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }
}
