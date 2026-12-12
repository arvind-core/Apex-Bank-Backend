package com.apexbank.modules.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AccountLifecycleDomainTest {
    private static final Instant OPENED = Instant.parse("2026-01-01T00:00:00Z");

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 2161})
    void rejectsDurationsOutsideTheAllowedRange(long hours) {
        var account = opened();
        assertThatThrownBy(() -> account.suspend(Duration.ofHours(hours), OPENED.plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(account.getStatus()).isEqualTo(Account.Status.ACTIVE);
        assertThat(account.getSuspendedUntil()).isNull();
    }

    @Test
    void acceptsNinetyDaysAndExpiresAtTheExactDeadlineWithoutChangingBalance() {
        var account = opened();
        Instant start = OPENED.plusSeconds(1);
        var amount = Money.positive(new BigDecimal("42.50"));
        account.applyOpeningCredit(amount);
        account.suspend(Duration.ofDays(90), start);
        Instant end = start.plus(Duration.ofDays(90));

        assertThat(account.getSuspendedUntil()).isEqualTo(end);
        assertThat(account.expireLifecycle(end.minusNanos(1_000))).isFalse();
        assertThat(account.getStatus()).isEqualTo(Account.Status.SUSPENDED);
        assertThat(account.expireLifecycle(end)).isTrue();
        assertThat(account.expireLifecycle(end)).isFalse();
        assertThat(account.getStatus()).isEqualTo(Account.Status.ACTIVE);
        assertThat(account.getSuspendedUntil()).isNull();
        assertThat(account.balance()).isEqualTo(amount);
    }

    @Test
    void manualReactivationClearsTheDeadline() {
        var account = opened();
        Instant start = OPENED.plusSeconds(1);
        account.suspend(Duration.ofHours(1), start);

        account.reactivate(start.plusSeconds(30));

        assertThat(account.getStatus()).isEqualTo(Account.Status.ACTIVE);
        assertThat(account.getSuspendedUntil()).isNull();
        assertThat(account.expireLifecycle(start.plusSeconds(3600))).isFalse();
    }

    private static Account opened() {
        return Account.open(UUID.randomUUID(), UUID.randomUUID(), AccountType.SAVINGS, OPENED);
    }
}
