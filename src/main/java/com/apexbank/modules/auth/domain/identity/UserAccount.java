package com.apexbank.modules.auth.domain.identity;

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
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;

@Entity
@Table(name = "user_account")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UserAccount {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "login_id", nullable = false, unique = true, length = 64)
    private String loginId;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 32)
    private UserRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private UserAccountStatus status;

    @Column(name = "manager_access_generation")
    private UUID managerAccessGeneration;

    // PostgreSQL owns the revision, including increments from related identities.
    @Generated(event = {EventType.INSERT, EventType.UPDATE})
    @Column(name = "auth_revision", nullable = false, insertable = false, updatable = false)
    private long authRevision = 1;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    private UserAccount(
            String loginId,
            String passwordHash,
            UserRole role,
            UserAccountStatus status,
            Instant createdAt
    ) {
        this.loginId = normalizeLoginId(loginId);
        this.passwordHash = requireNonBlank(passwordHash, "passwordHash");
        this.role = Objects.requireNonNull(role, "role must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        Instant timestamp = Objects.requireNonNull(createdAt, "now must not be null");
        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public static UserAccount create(
            String loginId,
            String passwordHash,
            UserRole role,
            Instant now
    ) {
        return new UserAccount(
                loginId,
                passwordHash,
                role,
                UserAccountStatus.ACTIVE,
                now
        );
    }

    public UUID requireCustomerAccountId() {
        if (role != UserRole.CUSTOMER) {
            throw new IllegalArgumentException(
                    "User account must have role CUSTOMER"
            );
        }

        if (id == null) {
            throw new IllegalStateException(
                    "Customer user account must be persisted"
            );
        }

        return id;
    }

    public void replaceCustomerPasswordHash(String encodedPassword, Instant now) {
        requireCustomerAccountId();
        this.passwordHash = requireNonBlank(encodedPassword, "passwordHash");
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void replaceEmployeePasswordHash(String encodedPassword, Instant now) {
        if (!role.isEmployee() || id == null || status == UserAccountStatus.LOCKED
                || !AuthenticationPasswordHash.supports(encodedPassword)) {
            throw new IllegalStateException("Cannot set the employee credential");
        }
        this.passwordHash = encodedPassword;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void beginManagerReenrollment(UUID generation, String placeholderHash, Instant now) {
        if (role != UserRole.MANAGER || status != UserAccountStatus.INACTIVE || generation == null
                || generation.equals(managerAccessGeneration)) {
            throw new IllegalStateException("Manager cannot begin re-enrollment");
        }
        replaceEmployeePasswordHash(placeholderHash, now);
        managerAccessGeneration = generation;
    }

    public boolean matchesManagerAccessGeneration(UUID generation) {
        return role != UserRole.MANAGER || Objects.equals(managerAccessGeneration, generation);
    }

    public void recordLogin(Instant loginAt) {
        Instant timestamp = Objects.requireNonNull(loginAt, "loginAt must not be null");
        this.lastLoginAt = timestamp;
        this.updatedAt = timestamp;
    }

    public void lock(Instant now) {
        this.status = UserAccountStatus.LOCKED;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void activate(Instant now) {
        this.status = UserAccountStatus.ACTIVE;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void deactivate(Instant now) {
        this.status = UserAccountStatus.INACTIVE;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public static String normalizeLoginId(String loginId) {

        if (loginId == null || loginId.isBlank()) {
            throw invalidLoginId();
        }

        String normalized = loginId.trim();

        if (normalized.isBlank()
                || normalized.length() > 64
                || normalized.codePoints()
                .anyMatch(Character::isISOControl)) {

            throw invalidLoginId();
        }

        return normalized;
    }

    private static IllegalArgumentException invalidLoginId() {

        return new IllegalArgumentException("Invalid loginId");
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        return value;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof UserAccount other)) {
            return false;
        }
        return id != null && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
