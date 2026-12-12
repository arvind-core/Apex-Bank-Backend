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
import java.util.regex.Pattern;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "upi")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Upi {

    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{2,29}");

    public static boolean isValidPrefix(String prefix) {
        return prefix != null && PREFIX.matcher(prefix).matches();
    }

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

    @Column(name = "custom_primary", nullable = false)
    private boolean customPrimary;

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
            String address,
            UpiType type,
            UpiStatus status,
            UUID accountId,
            Instant now
    ) {

        this.customerId = Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        this.upiAddress = Objects.requireNonNull(address);
        this.type = type;
        this.status = status;
        this.accountId = accountId;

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

        return new Upi(customerId, DefaultUpiAddress.generate(phoneNumber, bankSuffix),
                UpiType.DEFAULT_PHONE, UpiStatus.RESERVED, null, now);
    }

    public static Upi createCustom(UUID customerId, UUID accountId, String address, Instant now) {
        return new Upi(customerId, address, UpiType.CUSTOM, UpiStatus.ACTIVE, Objects.requireNonNull(accountId), now);
    }

    public void setCustomPrimary(boolean primary, Instant now) {
        if (type != UpiType.CUSTOM) {
            throw new IllegalStateException("Primary selection requires a custom UPI");
        }
        customPrimary = primary;
        updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
    }
}
