package com.apexbank.modules.idempotency.application.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyScopeTest {

    private static final UUID OWNER = UUID.randomUUID();

    private static final UUID CHALLENGE = UUID.randomUUID();

    @Test
    void authenticatedScopeContainsOnlyUserAccountOwnership() {
        var scope = IdempotencyService.Scope.authenticated(
                OWNER,
                "TEST_TRANSFER"
        );

        assertThat(scope.userAccountId()).isEqualTo(OWNER);
        assertThat(scope.registrationChallengeReference()).isNull();
        assertThat(scope.operationType()).isEqualTo("TEST_TRANSFER");
    }

    @Test
    void registrationScopeContainsOnlyChallengeOwnership() {
        var scope = IdempotencyService.Scope.registration(CHALLENGE);

        assertThat(scope.userAccountId()).isNull();
        assertThat(scope.registrationChallengeReference())
                .isEqualTo(CHALLENGE);

        assertThat(scope.operationType())
                .isEqualTo("REGISTRATION_COMPLETION");
    }

    @Test
    void rejectsScopeWithoutOwnership() {
        assertThatThrownBy(() ->
                new IdempotencyService.Scope(
                        null,
                        null,
                        "TEST_TRANSFER"
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsScopeWithBothOwnershipTypes() {
        assertThatThrownBy(() ->
                new IdempotencyService.Scope(
                        OWNER,
                        CHALLENGE,
                        "REGISTRATION_COMPLETION"
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void authenticatedScopeCannotRepresentRegistrationCompletion() {
        assertThatThrownBy(() ->
                IdempotencyService.Scope.authenticated(
                        OWNER,
                        "REGISTRATION_COMPLETION"
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registrationScopeCannotRepresentAuthenticatedOperation() {
        assertThatThrownBy(() ->
                new IdempotencyService.Scope(
                        null,
                        CHALLENGE,
                        "TEST_TRANSFER"
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "lowercase",
            "INVALID-OPERATION",
            "1OPERATION"
    })
    void rejectsMalformedOperationTypes(String operationType) {
        assertThatThrownBy(() ->
                IdempotencyService.Scope.authenticated(
                        OWNER,
                        operationType
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOversizedOperationType() {
        assertThatThrownBy(() ->
                IdempotencyService.Scope.authenticated(
                        OWNER,
                        "A".repeat(65)
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }
}