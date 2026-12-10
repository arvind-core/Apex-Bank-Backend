package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.login.LoginAbuseProtection.Outcome;
import com.apexbank.modules.auth.application.login.LoginCredentialVerifier.VerifiedIdentity;
import com.apexbank.shared.exception.ApexBankException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LoginServiceTest {
    private static final String LOGIN_ID = "Private-Customer";
    private static final String PASSWORD = "  private-password-😀  ";
    private static final String IP = "192.0.2.11";
    private static final LoginCredentials INPUT = new LoginCredentials(LOGIN_ID, PASSWORD);
    private final LoginAbuseProtection abuse = mock(LoginAbuseProtection.class);
    private final LoginCredentialVerifier verifier = mock(LoginCredentialVerifier.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final LoginAbuseProtection.Reservation reservation = mock(LoginAbuseProtection.Reservation.class);
    private final VerifiedIdentity identity = mock(VerifiedIdentity.class);
    private final UUID accountId = UUID.randomUUID();
    private LoginService service;

    @BeforeEach
    void setUp() {
        service = new LoginService(abuse, verifier, audit, manager);
        when(abuse.admit(LOGIN_ID, IP)).thenReturn(reservation);
        when(manager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        when(identity.accountId()).thenReturn(accountId);
    }

    @Test
    void admissionPrecedesVerificationAndSettlementPrecedesCommittedAudit() {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(Optional.of(identity));
        assertThat(service.verifyCredentials("  " + LOGIN_ID + "  ", PASSWORD, IP))
                .isSameAs(identity);
        var order = inOrder(abuse, verifier, manager, audit);
        order.verify(abuse).admit(LOGIN_ID, IP);
        order.verify(verifier).verify(INPUT, LoginAudience.CUSTOMER);
        order.verify(abuse).settle(reservation, Outcome.CREDENTIALS_ACCEPTED);
        order.verify(manager).getTransaction(any(TransactionDefinition.class));
        order.verify(audit).recordSystemEvent("LOGIN_CREDENTIALS_ACCEPTED", "USER_ACCOUNT", accountId.toString());
        order.verify(manager).commit(any());
        order.verifyNoMoreInteractions();
    }

    @Test
    void rejectionSettlesBeforeGenericAuthenticationFailure() {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(Optional.empty());
        assertError(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", this::invoke);
        var order = inOrder(abuse, verifier);
        order.verify(abuse).admit(LOGIN_ID, IP);
        order.verify(verifier).verify(INPUT, LoginAudience.CUSTOMER);
        order.verify(abuse).settle(reservation, Outcome.CREDENTIALS_REJECTED);
        order.verifyNoMoreInteractions();
        verifyNoInteractions(audit, manager);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RATE_LIMIT_EXCEEDED", "AUTHENTICATION_TEMPORARILY_BLOCKED", "LOGIN_RATE_LIMIT_UNAVAILABLE"})
    void admissionRejectionNeverQueriesCredentialsOrAudits(String code) {
        HttpStatus status = code.equals("LOGIN_RATE_LIMIT_UNAVAILABLE")
                ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.TOO_MANY_REQUESTS;
        when(abuse.admit(LOGIN_ID, IP)).thenThrow(new ApexBankException(code, status, "Rejected"));
        assertError(status, code, this::invoke);
        verifyNoInteractions(verifier, audit, manager);
        verify(abuse, never()).settle(any(), any());
    }

    @Test
    void employeeAdmissionPrecedesVerificationForAnUnknownIdentity() {
        when(abuse.admitEmployee(LOGIN_ID, IP)).thenReturn(reservation);
        when(verifier.verify(INPUT, LoginAudience.EMPLOYEE)).thenReturn(Optional.empty());

        assertError(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED",
                () -> service.verifyEmployeeCredentials(LOGIN_ID, PASSWORD, IP));

        var order = inOrder(abuse, verifier);
        order.verify(abuse).admitEmployee(LOGIN_ID, IP);
        order.verify(verifier).verify(INPUT, LoginAudience.EMPLOYEE);
        order.verify(abuse).settle(reservation, Outcome.CREDENTIALS_REJECTED);
        order.verifyNoMoreInteractions();
        verifyNoInteractions(audit, manager);
    }

    @Test
    void unavailableEmployeeAdmissionNeverQueriesCredentialStore() {
        when(abuse.admitEmployee(LOGIN_ID, IP)).thenThrow(new ApexBankException(
                "LOGIN_RATE_LIMIT_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE, "Unavailable"));

        assertError(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_RATE_LIMIT_UNAVAILABLE",
                () -> service.verifyEmployeeCredentials(LOGIN_ID, PASSWORD, IP));

        verifyNoInteractions(verifier, audit, manager);
    }

    @Test
    void invalidInputNeverCallsAbuseProtectionOrVerifier() {
        assertError(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                () -> service.verifyCredentials(LOGIN_ID, "", IP));
        verifyNoInteractions(abuse, verifier, audit, manager);
    }

    @Test
    void technicalVerificationFailureLeavesReservationCharged() {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenThrow(new ApexBankException("AUTHENTICATION_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE, "Authentication is temporarily unavailable."));
        assertError(HttpStatus.SERVICE_UNAVAILABLE, "AUTHENTICATION_UNAVAILABLE", this::invoke);
        verify(abuse, never()).settle(any(), any());
        verifyNoInteractions(audit, manager);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void settlementFailureTakesPrecedenceOverCredentialResult(boolean accepted) {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(accepted ? Optional.of(identity) : Optional.empty());
        doThrow(new ApexBankException("LOGIN_RATE_LIMIT_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication is temporarily unavailable."))
                .when(abuse).settle(reservation, accepted ? Outcome.CREDENTIALS_ACCEPTED : Outcome.CREDENTIALS_REJECTED);
        assertError(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_RATE_LIMIT_UNAVAILABLE", this::invoke);
        verifyNoInteractions(audit, manager);
        verify(abuse, times(1)).settle(any(), any());
    }

    @Test
    void auditFailureRollsBackAndPreventsAcceptance() {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(Optional.of(identity));
        doThrow(new IllegalStateException("private-audit-provider-diagnostic"))
                .when(audit).recordSystemEvent("LOGIN_CREDENTIALS_ACCEPTED", "USER_ACCOUNT", accountId.toString());
        assertError(HttpStatus.SERVICE_UNAVAILABLE, "AUTHENTICATION_UNAVAILABLE", this::invoke);
        verify(manager).rollback(any());
        verify(manager, never()).commit(any());
        verify(abuse, times(1)).settle(reservation, Outcome.CREDENTIALS_ACCEPTED);
    }

    @Test
    void auditCommitFailurePreventsAcceptance() {
        when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(Optional.of(identity));
        doThrow(new IllegalStateException("private-audit-provider-diagnostic")).when(manager).commit(any());
        assertError(HttpStatus.SERVICE_UNAVAILABLE, "AUTHENTICATION_UNAVAILABLE", this::invoke);
        verify(abuse, times(1)).settle(reservation, Outcome.CREDENTIALS_ACCEPTED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transactionBoundaryRejectsBeforeAnyWork(boolean actualTransaction) {
        if (actualTransaction) TransactionSynchronizationManager.setActualTransactionActive(true);
        else TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(this::invoke).isInstanceOf(IllegalTransactionStateException.class);
            verifyNoInteractions(abuse, verifier, audit, manager);
        } finally {
            if (actualTransaction) TransactionSynchronizationManager.setActualTransactionActive(false);
            else TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void serviceLogsContainOnlySafeStageOutcomes() {
        Logger logger = (Logger) LoggerFactory.getLogger(LoginService.class);
        Level oldLevel = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.setContext(logger.getLoggerContext());
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.INFO);
        try {
            when(verifier.verify(INPUT, LoginAudience.CUSTOMER)).thenReturn(Optional.empty(), Optional.of(identity), Optional.of(identity));
            assertError(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", this::invoke);
            assertThat(invoke()).isSameAs(identity);
            doThrow(new IllegalStateException("private-audit-provider-diagnostic " + PASSWORD))
                    .when(audit).recordSystemEvent("LOGIN_CREDENTIALS_ACCEPTED", "USER_ACCOUNT", accountId.toString());
            assertError(HttpStatus.SERVICE_UNAVAILABLE, "AUTHENTICATION_UNAVAILABLE", this::invoke);
            assertThat(capture.list).hasSize(3);
            assertThat(capture.list.stream().map(e -> e.getKeyValuePairs().stream()
                    .filter(p -> p.key.equals("outcome")).findFirst().orElseThrow().value).toList())
                    .containsExactly("REJECTED", "CREDENTIALS_ACCEPTED", "FAILED");
            for (var event : capture.list) {
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs())
                        .doesNotContain(LOGIN_ID, PASSWORD, IP, accountId.toString(),
                                "private-audit-provider-diagnostic", "LOGIN_SUCCEEDED");
            }
        } finally {
            logger.detachAppender(capture);
            capture.stop();
            logger.setLevel(oldLevel);
        }
    }

    @Test
    void missingReservationFailsClosedBeforeVerification() {
        when(abuse.admit(LOGIN_ID, IP)).thenReturn(null);
        assertError(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_RATE_LIMIT_UNAVAILABLE", this::invoke);
        verifyNoInteractions(verifier, audit, manager);
        verify(abuse, never()).settle(any(), any());
    }

    @Test
    void disabledServletLoginDoesNotCreateCredentialComponents() {
        new org.springframework.boot.test.context.runner.WebApplicationContextRunner()
                .withUserConfiguration(LoginService.class, LoginCredentialVerifier.class, LoginPasswordVerifier.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(LoginService.class)
                            .doesNotHaveBean(LoginCredentialVerifier.class)
                            .doesNotHaveBean(LoginPasswordVerifier.class);
                });
    }

    @Test
    void nonWebBootstrapDoesNotCreateCredentialComponentsEvenWhenEnabled() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(LoginService.class, LoginCredentialVerifier.class, LoginPasswordVerifier.class)
                .withPropertyValues("apexbank.auth.login.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(LoginService.class)
                            .doesNotHaveBean(LoginCredentialVerifier.class)
                            .doesNotHaveBean(LoginPasswordVerifier.class);
                });
    }

    private VerifiedIdentity invoke() { return service.verifyCredentials(LOGIN_ID, PASSWORD, IP); }

    private static void assertError(HttpStatus status, String code, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApexBankException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
            assertThat(e.getCause()).isNull();
            assertThat(e.getDetails()).isNull();
            assertThat(e.getMessage()).doesNotContain(LOGIN_ID, PASSWORD, IP, "private-audit-provider-diagnostic");
        });
    }
}
