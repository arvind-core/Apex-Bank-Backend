package com.apexbank.modules.card.support;

import com.apexbank.modules.account.application.branchtransfer.BranchTransferExecution;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Details;
import com.apexbank.modules.account.application.branchtransfer.BranchTransfers;
import com.apexbank.modules.account.application.branchtransfer.RelocateAccount;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.modules.organization.application.branch.CreateBranch;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public abstract class DebitCardFixtures {
    @Autowired protected JdbcClient jdbc;
    @Autowired private EntityManager entities;
    @Autowired protected PlatformTransactionManager transactions;
    @Autowired private CustomerIdentityService customers;
    @Autowired private DefaultUpiReservationService reservations;
    @Autowired private CreateBranch createBranch;
    @Autowired private InjectCentralFunds centralFunds;
    @Autowired private OpenCustomerAccount opening;
    @Autowired private RelocateAccount relocation;
    @Autowired private BranchTransfers transfers;
    @Autowired private BranchTransferExecution execution;
    @Autowired private ReadFinancialActivity financialActivity;

    protected Actor admin;
    protected UUID branch;
    protected Actor branchManager;
    private long phone = 7_100_000_000L;

    protected ReadFinancialActivity.Page activity(Dates dates, Type type, UUID branch, Status status) {
        return financialActivity.list(admin, new ReadFinancialActivity.Query(dates, type, branch, status,
                0, 100, ReadFinancialActivity.Sort.DESCENDING));
    }

    @BeforeAll
    protected void prepareBank() {
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, initial_branch_funding,
                    initial_savings_account_funding, initial_current_account_funding, created_at, updated_at)
                VALUES (1, 6, 300, 5, 120, 30, 5, 20, 20, now(), now())
                """).update();
        admin = actor(UserRole.ADMIN);
        branchManager = actor(UserRole.MANAGER);
        centralFunds.inject(admin, key(), new BigDecimal("10000"), "Debit card test funding");
        branch = createBranch.create(admin, key(), "DEBIT-CARD", "Debit Card Fixture Branch",
                "Fixture Address", branchManager.employeeId()).branchId();
    }

    protected void activationPolicy(String mode) {
        jdbc.sql("""
                UPDATE bank_configuration SET debit_card_policy = CAST(:policy AS jsonb) WHERE id = 1
                """).param("policy", """
                {"savingsEligible":true,"currentEligible":false,"expiryDays":365,
                 "domesticTransaction":{"minimum":0,"defaultAmount":25,"maximum":100},
                 "domesticMonthly":{"minimum":0,"defaultAmount":50,"maximum":100},
                 "internationalTransaction":{"minimum":0,"defaultAmount":10,"maximum":100},
                 "internationalMonthly":{"minimum":0,"defaultAmount":20,"maximum":100},
                 "activationVerification":"%s","pinLength":4,"maxPinAttempts":3,"pinBlockSeconds":60,
                 "requireManagerApprovalForLimitIncrease":true,"limitRequestValidityHours":24}
                """.formatted(mode)).update();
    }

    protected UUID account() {
        return account(actor(UserRole.CUSTOMER), AccountType.SAVINGS);
    }

    protected UUID account(Actor actor, AccountType type) {
        return account(actor, type, branch);
    }

    protected UUID account(Actor actor, AccountType type, UUID branchId) {
        return opening.open(actor, key(), type, branchId).accountId();
    }

    protected UUID createBranchFor(Actor manager) {
        return createBranch.create(admin, key(), "CARD-" + key().substring(0, 8).toUpperCase(java.util.Locale.ROOT), "Other Card Branch",
                "Other Fixture Address", manager.employeeId()).branchId();
    }

    protected UUID zeroBalanceAccount(Actor owner) {
        return zeroBalanceAccount(owner, AccountType.SAVINGS);
    }

    protected UUID zeroBalanceAccount(Actor owner, AccountType type) {
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                SELECT gen_random_uuid(), id, :branch, :type, 0, 'ACTIVE', now(), now()
                  FROM customer WHERE user_account_id = :owner
                RETURNING id
                """).param("branch", branch).param("owner", owner.userId()).param("type", type.name()).query(UUID.class).single();
    }

    protected RelocateAccount.Result relocate(UUID account, UUID source, UUID destination) {
        var customer = jdbc.sql("SELECT customer_id FROM account WHERE id = :id").param("id", account)
                .query(UUID.class).single();
        return new TransactionTemplate(transactions).execute(tx -> relocation.relocate(null, customer, account, source, destination));
    }

    protected Details moveApprovedAccount(Actor owner, UUID account, UUID source, UUID target,
                                          Actor destinationManager, Consumer<Instant> advanceClock) {
        var request = transfers.create(owner, account, target, "Simulated branch relocation", key());
        transfers.decide(branchManager, source, request.requestId(), BranchTransfers.Decision.APPROVE, null, key());
        var approved = transfers.decide(destinationManager, target, request.requestId(),
                BranchTransfers.Decision.APPROVE, null, key());
        advanceClock.accept(approved.scheduledAt());
        execution.process(approved.scheduledAt(), () -> 45_000);
        return transfers.customerDetails(owner, request.requestId());
    }

    protected Actor actor(UserRole role) {
        return new TransactionTemplate(transactions).execute(status -> {
            String label = key().substring(0, 20);
            Instant now = Instant.now();
            var user = UserAccount.create("debit-" + label, "fixture-hash", role, now);
            entities.persist(user);
            if (role == UserRole.CUSTOMER) {
                entities.flush();
                var profile = new CustomerIdentityService.Profile("Debit Card Customer", LocalDate.of(1990, 1, 1),
                        label + "@example.test", Long.toString(++phone),
                        new CustomerIdentityService.Address("Fixture Address", null, "Indore", "Madhya Pradesh", "452001", "IN"),
                        null);
                UUID customer = customers.create(user.getId(), profile, false, false);
                reservations.reserve(customer);
                return new Actor(user.getId(), role.name(), null);
            }
            var employee = Employee.create(user, label, "Debit Card Staff", label + "@example.test", now);
            entities.persist(employee);
            return new Actor(user.getId(), role.name(), employee.getId());
        });
    }

    protected long persistedAuthRevision(Actor actor) {
        return jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id")
                .param("id", actor.userId()).query(Long.class).single();
    }

    protected static String key() {
        return UUID.randomUUID().toString();
    }

    public record Actor(UUID userId, String role, UUID employeeId) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }
    }
}
