package com.apexbank.modules.customer.domain.preferences;

import com.apexbank.modules.customer.domain.identity.Customer;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@Table(name = "customer_preferences")
@DynamicUpdate
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CustomerPreferences {

    @Id
    @Column(
            name = "customer_id",
            nullable = false,
            updatable = false
    )
    private UUID customerId;

    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(
            name = "customer_id",
            nullable = false,
            updatable = false
    )
    private Customer customer;

    @Column(
            name = "marketing_email_enabled",
            nullable = false
    )
    private boolean marketingEmailEnabled;

    @Column(
            name = "non_critical_telegram_enabled",
            nullable = false
    )
    private boolean nonCriticalTelegramEnabled;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    private CustomerPreferences(
            Customer customer,
            boolean marketingEmailEnabled,
            boolean nonCriticalTelegramEnabled,
            Instant now
    ) {
        this.customer = Objects.requireNonNull(
                customer, "customer must not be null"
        );

        Instant timestamp = Objects.requireNonNull(
                now, "now must not be null"
        );

        if (timestamp.isBefore(customer.getCreatedAt())) {
            throw new IllegalArgumentException(
                    "Preferences cannot predate the customer"
            );
        }

        this.marketingEmailEnabled = marketingEmailEnabled;
        this.nonCriticalTelegramEnabled =
                nonCriticalTelegramEnabled;

        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public static CustomerPreferences create(
            Customer customer,
            boolean marketingEmailEnabled,
            boolean nonCriticalTelegramEnabled,
            Instant now
    ) {
        return new CustomerPreferences(
                customer,
                marketingEmailEnabled,
                nonCriticalTelegramEnabled,
                now
        );
    }

    public void update(boolean marketingEmailEnabled, boolean nonCriticalTelegramEnabled, Instant now) {
        if (this.marketingEmailEnabled == marketingEmailEnabled
                && this.nonCriticalTelegramEnabled == nonCriticalTelegramEnabled) {
            return;
        }

        Instant timestamp = Objects.requireNonNull(now, "now must not be null");
        this.updatedAt = timestamp.isAfter(updatedAt) ? timestamp : updatedAt;
        this.marketingEmailEnabled = marketingEmailEnabled;
        this.nonCriticalTelegramEnabled = nonCriticalTelegramEnabled;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }

        if (!(other instanceof CustomerPreferences preferences)) {
            return false;
        }

        return customerId != null
                && customerId.equals(preferences.getCustomerId());
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}