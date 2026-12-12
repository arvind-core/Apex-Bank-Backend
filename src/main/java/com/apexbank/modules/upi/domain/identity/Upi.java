package com.apexbank.modules.upi.domain.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "upi")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Upi {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(
            name = "customer_id",
            nullable = false,
            updatable = false
    )
    private UUID customerId;

    @Column(
            name = "upi_address",
            nullable = false,
            unique = true,
            updatable = false,
            columnDefinition = "TEXT"
    )
    private String upiAddress;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "type",
            nullable = false,
            updatable = false,
            length = 32
    )
    private UpiType type;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private UpiStatus status;

    @Column(name = "account_id")
    private UUID accountId;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    private Upi(
            UUID customerId,
            String phoneNumber,
            String bankSuffix,
            Instant now
    ) {

        this.customerId = Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        this.upiAddress = DefaultUpiAddress.generate(
                phoneNumber,
                bankSuffix
        );

        this.type = UpiType.DEFAULT_PHONE;
        this.status = UpiStatus.RESERVED;
        this.accountId = null;

        Instant timestamp = Objects.requireNonNull(
                now,
                "now must not be null"
        );

        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public void activateDefaultForOpening(UUID accountId, Instant now) {
        if (type != UpiType.DEFAULT_PHONE || status != UpiStatus.RESERVED || this.accountId != null) {
            throw new IllegalStateException("Opening activation requires a reserved default phone UPI");
        }
        mapDefault(accountId, now);
    }

    public boolean remapDefault(UUID accountId, Instant now) {
        if (type != UpiType.DEFAULT_PHONE) {
            throw new IllegalStateException("Remapping requires the default phone UPI");
        }
        if (accountId.equals(this.accountId)) {
            return false;
        }
        mapDefault(accountId, now);
        return true;
    }

    private void mapDefault(UUID accountId, Instant now) {
        this.accountId = Objects.requireNonNull(accountId);
        this.status = UpiStatus.ACTIVE;
        this.updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
    }

    public void reserveAfterClosure(UUID closedAccountId, Instant now) {
        if (type == UpiType.DEFAULT_PHONE && closedAccountId.equals(accountId)) {
            accountId = null;
            status = UpiStatus.RESERVED;
            updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
        }
    }

    public static Upi reserveDefault(
            UUID customerId,
            String phoneNumber,
            String bankSuffix,
            Instant now
    ) {

        return new Upi(
                customerId,
                phoneNumber,
                bankSuffix,
                now
        );
    }
}