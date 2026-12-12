package com.apexbank.modules.auth.application.login;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.IdentityEligibilityService;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {

        "apexbank.auth.login.enabled=false",

        "apexbank.auth.otp.enabled=false"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@DirtiesContext(
        classMode = DirtiesContext.ClassMode.AFTER_CLASS
)
class LoginCredentialVerifierIntegrationTest {

    private static final String PASSWORD =
            "  Test-Only-Login-Password!2026😀  ";

    private static final AtomicInteger PHONE_SEQUENCE =
            new AtomicInteger(100_000_000);

    @Autowired
    private UserAccountRepository accountRepository;

    @Autowired
    private EmployeeRepository employeeRepository;

    @Autowired
    private CustomerIdentityService customerIdentityService;

    @Autowired
    private IdentityEligibilityService eligibilityService;

    @Autowired
    private AuthenticationEmailResolver emailResolver;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbc;

    private TransactionTemplate transaction;

    private LoginCredentialVerifier verifier;

    @BeforeEach
    void setUp() {

        transaction =
                new TransactionTemplate(transactionManager);

        verifier = createVerifier(
                accountRepository,
                passwordEncoder
        );
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void acceptsEligibleAccountWithoutEstablishingAuthentication(
            UserRole role
    ) {

        AccountFixture fixture =
                createAccount(role, true);

        UserAccount before =
                reload(fixture);

        var authenticationBefore =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();

        var result = verifier.verify(
                credentials(fixture), fixture.audience());

        assertThat(result).isPresent();

        var identity = result.orElseThrow();

        assertThat(identity.accountId())
                .isEqualTo(fixture.accountId());

        assertThat(identity.role())
                .isEqualTo(role);

        assertThat(identity.toString())

                .isEqualTo(
                        "VerifiedIdentity[REDACTED]"
                )

                .doesNotContain(

                        fixture.accountId().toString(),

                        fixture.loginId(),

                        PASSWORD,

                        before.getPasswordHash()
                );

        UserAccount after =
                reload(fixture);

        assertThat(after.getLastLoginAt())
                .isNull();

        assertThat(after.getStatus())
                .isEqualTo(
                        UserAccountStatus.ACTIVE
                );

        assertThat(after.getUpdatedAt())
                .isEqualTo(before.getUpdatedAt());

        assertThat(after.getPasswordHash())
                .isEqualTo(before.getPasswordHash());

        assertThat(
                SecurityContextHolder
                        .getContext()
                        .getAuthentication()
        ).isSameAs(authenticationBefore);

        assertOutsideTransaction();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void rejectsAccountWithoutRequiredIdentityRecord(
            UserRole role
    ) {

        AccountFixture fixture =
                createAccount(role, false);

        assertThat(
                verifier.verify(credentials(fixture), fixture.audience())
        ).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
            value = UserAccountStatus.class,
            names = {"LOCKED", "INACTIVE"}
    )
    void rejectsNonActiveAccountEvenWithCorrectPassword(
            UserAccountStatus status
    ) {

        AccountFixture fixture =
                createAccount(UserRole.MANAGER, true);

        transaction.executeWithoutResult(ignored -> {

            UserAccount account =
                    accountRepository
                            .findByIdForUpdate(
                                    fixture.accountId()
                            )
                            .orElseThrow();

            if (status == UserAccountStatus.LOCKED) {

                account.lock(Instant.now());

            } else {

                account.deactivate(Instant.now());
            }
        });

        assertThat(
                verifier.verify(credentials(fixture), fixture.audience())
        ).isEmpty();

        assertThat(reload(fixture).getStatus())
                .isEqualTo(status);

        assertThat(reload(fixture).getLastLoginAt())
                .isNull();
    }

    @Test
    void rejectsIncorrectPasswordForEligibleAccount() {

        AccountFixture fixture =
                createAccount(UserRole.CUSTOMER, true);

        assertThat(
                verifier.verify(

                        new LoginCredentials(

                                fixture.loginId(),

                                "incorrect-password"
                        ), LoginAudience.CUSTOMER
                )
        ).isEmpty();

        assertThat(reload(fixture).getLastLoginAt())
                .isNull();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void wrongAudienceUsesDummyVerificationWithoutCheckingStoredHash(UserRole role) {
        AccountFixture fixture = createAccount(role, true);
        PasswordEncoder encoder = spy(passwordEncoder);
        LoginCredentialVerifier scopedVerifier = createVerifier(accountRepository, encoder);
        String storedHash = reload(fixture).getPasswordHash();
        LoginAudience wrongAudience = role == UserRole.CUSTOMER ? LoginAudience.EMPLOYEE : LoginAudience.CUSTOMER;

        assertThat(scopedVerifier.verify(credentials(fixture), wrongAudience)).isEmpty();

        var checkedHash = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(encoder).matches(org.mockito.ArgumentMatchers.eq(PASSWORD), checkedHash.capture());
        assertThat(checkedHash.getValue()).isNotEqualTo(storedHash);
    }

    @Test
    void rejectsUnknownIdentity() {

        assertThat(
                verifier.verify(

                        new LoginCredentials(

                                "unknown-" + UUID.randomUUID(),

                                PASSWORD
                        ), LoginAudience.CUSTOMER
                )
        ).isEmpty();

        assertOutsideTransaction();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void evaluatesManagerDeactivationDeadline(
            boolean deadlineExpired
    ) {

        AccountFixture fixture =
                createAccount(UserRole.MANAGER, true);

        transaction.executeWithoutResult(ignored -> {

            accountRepository.findByIdForUpdate(
                    fixture.accountId()
            ).orElseThrow();

            Employee employee =
                    employeeRepository
                            .findByUserAccountId(
                                    fixture.accountId()
                            )
                            .orElseThrow();

            Instant now = Instant.now();

            Instant deadline = deadlineExpired

                    ? now.minusSeconds(3600)

                    : now.plusSeconds(3600);

            employee.scheduleDeactivation(
                    deadline,
                    now
            );
        });

        var result =
                verifier.verify(credentials(fixture), fixture.audience());

        if (deadlineExpired) {

            assertThat(result).isEmpty();

        } else {

            assertThat(result).isPresent();

            assertThat(result.orElseThrow().role())
                    .isEqualTo(UserRole.MANAGER);
        }

        // Login verification is not responsible for
        // executing the employee deactivation workflow.
        assertThat(reload(fixture).getStatus())
                .isEqualTo(UserAccountStatus.ACTIVE);

        assertThat(reload(fixture).getLastLoginAt())
                .isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {

            "PASSWORD",

            "STATUS",

            "LOGIN_ID",

            "ROLE",

            "UPDATED_AT",

            "EMPLOYEE",

            "STATUS_ABA",

            "PASSWORD_ABA",

            "EMPLOYEE_ABA"
    })
    void rejectsCredentialOrEligibilityChangesDuringPasswordVerification(
            String change
    ) {

        AccountFixture fixture =
                createAccount(UserRole.MANAGER, true);

        String originalHash =
                reload(fixture).getPasswordHash();

        PasswordEncoder changingEncoder =
                spy(passwordEncoder);

        UserAccountRepository revalidationAccounts = "ROLE".equals(change)
                ? mock(UserAccountRepository.class)
                : accountRepository;
        if ("ROLE".equals(change)) {
            when(revalidationAccounts.findByLoginId(fixture.loginId()))
                    .thenAnswer(ignored -> accountRepository.findByLoginId(fixture.loginId()));
        }
        LoginCredentialVerifier changingVerifier =
                createVerifier(
                        revalidationAccounts,
                        changingEncoder
                );

        AtomicInteger comparisonCount =
                new AtomicInteger();

        doAnswer(invocation -> {

            assertOutsideTransaction();

            String rawPassword =
                    invocation.getArgument(0);

            String storedHash =
                    invocation.getArgument(1);

            assertThat(storedHash)
                    .isEqualTo(originalHash);

            boolean matched = passwordEncoder.matches(
                    rawPassword,
                    storedHash
            );

            assertThat(matched).isTrue();

            comparisonCount.incrementAndGet();

            if ("ROLE".equals(change)) {
                assertThatThrownBy(() -> changePersistedState(fixture, change))
                        .isInstanceOf(DataIntegrityViolationException.class)
                        .hasMessageContaining("fk_employee_user_account_role");
                UserAccount changedRole = spy(reload(fixture));
                doReturn(UserRole.ADMIN).when(changedRole).getRole();
                doReturn(Optional.of(changedRole)).when(revalidationAccounts).findByIdForUpdate(fixture.accountId());
            } else {
                changePersistedState(fixture, change);
            }

            return matched;

        }).when(changingEncoder).matches(
                anyString(),
                anyString()
        );

        assertThat(

                changingVerifier.verify(
                        credentials(fixture), fixture.audience())

        ).isEmpty();

        assertThat(comparisonCount.get())
                .isEqualTo(1);

        assertThat(reload(fixture).getLastLoginAt())
                .isNull();

        assertOutsideTransaction();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void resolvesAuthoritativeEmailUnderAccountLock(UserRole role) {
        AccountFixture fixture = createAccount(role, true);
        String expectedEmail = jdbc.sql(role == UserRole.CUSTOMER
                        ? "SELECT email FROM customer WHERE user_account_id = :id"
                        : "SELECT email FROM employee WHERE user_account_id = :id")
                .param("id", fixture.accountId()).query(String.class).single();
        Optional<String> destination = transaction.execute(status -> emailResolver.resolve(
                accountRepository.findByIdForUpdate(fixture.accountId()).orElseThrow()));
        assertThat(destination).contains(expectedEmail);
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void missingRoleSpecificIdentityHasNoAuthenticationDestination(UserRole role) {
        AccountFixture fixture = createAccount(role, false);
        Optional<String> destination = transaction.execute(status -> emailResolver.resolve(
                accountRepository.findByIdForUpdate(fixture.accountId()).orElseThrow()));
        assertThat(destination).isEmpty();
    }

    @Test
    void invalidEmployeeDestinationCannotBeUsedForAuthentication() {
        AccountFixture fixture = createAccount(UserRole.MANAGER, true);
        jdbc.sql("UPDATE employee SET email = 'not-an-email' WHERE user_account_id = :id")
                .param("id", fixture.accountId()).update();
        Optional<String> destination = transaction.execute(status -> emailResolver.resolve(
                accountRepository.findByIdForUpdate(fixture.accountId()).orElseThrow()));
        assertThat(destination).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void emailChangeAndRestorationInvalidatePreviouslyVerifiedEvidence(UserRole role) {
        AccountFixture fixture = createAccount(role, true);
        var verified = verifier.verify(credentials(fixture), fixture.audience()).orElseThrow();
        String table = role == UserRole.CUSTOMER ? "customer" : "employee";
        String original = jdbc.sql("SELECT email FROM " + table + " WHERE user_account_id = :id")
                .param("id", fixture.accountId()).query(String.class).single();
        long revision = reload(fixture).getAuthRevision();
        assertThat(verified.authRevision()).isEqualTo(revision);
        transaction.executeWithoutResult(status -> {
            accountRepository.findByIdForUpdate(fixture.accountId()).orElseThrow();
            jdbc.sql("UPDATE " + table + " SET email = :email WHERE user_account_id = :id")
                    .param("email", UUID.randomUUID() + "@example.com")
                    .param("id", fixture.accountId()).update();
            jdbc.sql("UPDATE " + table + " SET email = :email WHERE user_account_id = :id")
                    .param("email", original).param("id", fixture.accountId()).update();
        });
        UserAccount after = reload(fixture);
        assertThat(after.getAuthRevision()).isEqualTo(revision + 2);
        assertThat(verified.matchesCurrentState(after)).isFalse();
        assertThat(verifier.verify(credentials(fixture), fixture.audience())).isPresent();
    }

    @Test
    void rollbackDoesNotAdvanceDurableRevision() {
        AccountFixture fixture = createAccount(UserRole.MANAGER, true);
        long revision = reload(fixture).getAuthRevision();
        transaction.executeWithoutResult(status -> {
            accountRepository.findByIdForUpdate(fixture.accountId()).orElseThrow();
            jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id")
                    .param("id", fixture.accountId()).update();
            assertThat(jdbc.sql("SELECT auth_revision FROM user_account WHERE id = :id")
                    .param("id", fixture.accountId()).query(Long.class).single()).isEqualTo(revision + 1);
            status.setRollbackOnly();
        });
        assertThat(reload(fixture).getAuthRevision()).isEqualTo(revision);
        assertThat(verifier.verify(credentials(fixture), fixture.audience())).isPresent();
    }

    @Test
    void rejectsInvocationInsideExistingDatabaseTransaction() {

        AccountFixture fixture =
                createAccount(UserRole.MANAGER, true);

        assertThatThrownBy(() ->

                transaction.executeWithoutResult(ignored ->

                        verifier.verify(
                                credentials(fixture), fixture.audience())
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertOutsideTransaction();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void databaseFailuresAreSanitizedAndFailClosed(
            boolean failDuringLookup
    ) {

        AccountFixture fixture =
                createAccount(UserRole.MANAGER, true);

        UserAccount existing =
                reload(fixture);

        UserAccountRepository failingRepository =
                mock(UserAccountRepository.class);

        String sensitiveMessage =

                "private-database-diagnostic "

                        + fixture.loginId()

                        + " "

                        + existing.getPasswordHash();

        var databaseFailure =
                new DataAccessResourceFailureException(
                        sensitiveMessage
                );

        if (failDuringLookup) {

            when(failingRepository.findByLoginId(
                    fixture.loginId()
            )).thenThrow(databaseFailure);

        } else {

            when(failingRepository.findByLoginId(
                    fixture.loginId()
            )).thenReturn(Optional.of(existing));

            when(failingRepository.findByIdForUpdate(
                    fixture.accountId()
            )).thenThrow(databaseFailure);
        }

        LoginCredentialVerifier failingVerifier =
                createVerifier(
                        failingRepository,
                        passwordEncoder
                );

        assertThatThrownBy(() ->

                failingVerifier.verify(
                        credentials(fixture), fixture.audience())

        ).isInstanceOfSatisfying(

                ApexBankException.class,

                exception -> {

                    assertThat(exception.getErrorCode())
                            .isEqualTo(
                                    "AUTHENTICATION_UNAVAILABLE"
                            );

                    assertThat(exception.getStatus())
                            .isEqualTo(
                                    HttpStatus.SERVICE_UNAVAILABLE
                            );

                    assertThat(exception.getMessage())
                            .isEqualTo(
                                    "Authentication is "
                                            + "temporarily unavailable."
                            );

                    assertThat(exception.getCause())
                            .isNull();

                    assertThat(exception.getDetails())
                            .isNull();
                }
        );

        assertOutsideTransaction();
    }

    private LoginCredentialVerifier createVerifier(
            UserAccountRepository repository,
            PasswordEncoder encoder
    ) {

        return new LoginCredentialVerifier(

                repository,

                eligibilityService,

                new LoginPasswordVerifier(encoder),

                transactionManager
        );
    }

    private AccountFixture createAccount(
            UserRole role,
            boolean createIdentity
    ) {

        String suffix =
                UUID.randomUUID().toString();

        String loginId =
                "login-" + suffix;

        String hash =
                passwordEncoder.encode(PASSWORD);

        return Objects.requireNonNull(

                transaction.execute(ignored -> {

                    Instant now = Instant.now();

                    UserAccount account =
                            accountRepository.saveAndFlush(

                                    UserAccount.create(

                                            loginId,

                                            hash,

                                            role,

                                            now
                                    )
                            );

                    if (createIdentity) {

                        if (role == UserRole.CUSTOMER) {

                            customerIdentityService.create(

                                    account.getId(),

                                    customerProfile(suffix),

                                    false,

                                    false
                            );

                        } else {

                            employeeRepository.saveAndFlush(

                                    Employee.create(

                                            account,

                                            "E" + suffix.substring(
                                                    0, 20
                                            ),

                                            "Login Test Employee",

                                            suffix + "@example.com",

                                            now
                                    )
                            );
                        }
                    }

                    return new AccountFixture(

                            account.getId(),

                            loginId,

                            role == UserRole.CUSTOMER ? LoginAudience.CUSTOMER : LoginAudience.EMPLOYEE
                    );
                })
        );
    }

    private static CustomerIdentityService.Profile customerProfile(
            String suffix
    ) {

        return new CustomerIdentityService.Profile(

                "Login Test Customer",

                LocalDate.of(2000, 1, 15),

                suffix + "@example.com",

                String.format(

                        Locale.ROOT,

                        "9%09d",

                        PHONE_SEQUENCE.incrementAndGet()
                ),

                new CustomerIdentityService.Address(

                        "Login Test Road",

                        null,

                        "Bengaluru",

                        "Karnataka",

                        "560001",

                        "IN"
                ),

                null
        );
    }

    private void changePersistedState(
            AccountFixture fixture,
            String change
    ) {

        int affectedRows = switch (change) {

            case "PASSWORD" -> jdbc.sql("""
                    UPDATE user_account
                    SET password_hash = :hash
                    WHERE id = :id
                    """)
                    .param(
                            "hash",
                            passwordEncoder.encode(
                                    "replacement-password"
                            )
                    )
                    .param("id", fixture.accountId())
                    .update();

            case "STATUS" -> jdbc.sql("""
                    UPDATE user_account
                    SET status = 'LOCKED'
                    WHERE id = :id
                    """)
                    .param("id", fixture.accountId())
                    .update();

            case "LOGIN_ID" -> jdbc.sql("""
                    UPDATE user_account
                    SET login_id = :loginId
                    WHERE id = :id
                    """)
                    .param(
                            "loginId",
                            "changed-" + UUID.randomUUID()
                    )
                    .param("id", fixture.accountId())
                    .update();

            case "ROLE" -> jdbc.sql("""
                    UPDATE user_account
                    SET role = 'ADMIN'
                    WHERE id = :id
                    """)
                    .param("id", fixture.accountId())
                    .update();

            case "UPDATED_AT" -> jdbc.sql("""
                    UPDATE user_account
                    SET updated_at =
                        updated_at + interval '1 second'
                    WHERE id = :id
                    """)
                    .param("id", fixture.accountId())
                    .update();

            case "EMPLOYEE" -> jdbc.sql("""
                    UPDATE employee
                    SET status = 'INACTIVE',
                        deactivation_scheduled_at = NULL
                    WHERE user_account_id = :id
                    """)
                    .param("id", fixture.accountId())
                    .update();

            case "STATUS_ABA" -> {
                jdbc.sql("UPDATE user_account SET status = 'LOCKED' WHERE id = :id")
                        .param("id", fixture.accountId()).update();
                yield jdbc.sql("UPDATE user_account SET status = 'ACTIVE' WHERE id = :id")
                        .param("id", fixture.accountId()).update();
            }
            case "PASSWORD_ABA" -> {
                String original = reload(fixture).getPasswordHash();
                jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                        .param("hash", passwordEncoder.encode("replacement-password"))
                        .param("id", fixture.accountId()).update();
                yield jdbc.sql("UPDATE user_account SET password_hash = :hash WHERE id = :id")
                        .param("hash", original).param("id", fixture.accountId()).update();
            }
            case "EMPLOYEE_ABA" -> {
                jdbc.sql("UPDATE employee SET status = 'INACTIVE' WHERE user_account_id = :id")
                        .param("id", fixture.accountId()).update();
                yield jdbc.sql("UPDATE employee SET status = 'ACTIVE' WHERE user_account_id = :id")
                        .param("id", fixture.accountId()).update();
            }

            default -> throw new AssertionError(
                    "Unsupported test mutation"
            );
        };

        assertThat(affectedRows)
                .isEqualTo(1);
    }

    private UserAccount reload(
            AccountFixture fixture
    ) {

        return accountRepository
                .findById(fixture.accountId())
                .orElseThrow();
    }

    private static LoginCredentials credentials(
            AccountFixture fixture
    ) {

        return new LoginCredentials(

                fixture.loginId(),

                PASSWORD
        );
    }

    private static void assertOutsideTransaction() {

        assertThat(
                TransactionSynchronizationManager
                        .isActualTransactionActive()
        ).isFalse();

        assertThat(
                TransactionSynchronizationManager
                        .isSynchronizationActive()
        ).isFalse();
    }

    private record AccountFixture(

            UUID accountId,

            String loginId,

            LoginAudience audience

    ) {

        @Override
        public String toString() {

            return "AccountFixture[REDACTED]";
        }
    }
}
