package com.apexbank.modules.organization.domain.branch;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.generator.EventType;

@Entity
@Table(name = "branch")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Branch {
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,31}");

    public enum Status { ACTIVE, INACTIVE, CLOSED }

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(updatable = false)
    private UUID id;

    @Column(nullable = false, unique = true, updatable = false, length = 32)
    private String branchCode;

    @Generated(event = EventType.INSERT)
    @Column(nullable = false, unique = true, insertable = false, updatable = false, length = 11)
    private String ifsc;

    @Column(nullable = false, length = 150)
    private String name;

    @Column(nullable = false, length = 255)
    private String address;

    private UUID currentManagerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    public static Branch open(String branchCode, String name, String address, UUID managerId, Instant now) {
        return open(new Details(branchCode, name, address), managerId, now);
    }

    public static Branch open(Details details, UUID managerId, Instant now) {
        Branch branch = new Branch();
        branch.branchCode = details.branchCode();
        branch.name = details.name();
        branch.address = details.address();
        branch.currentManagerId = Objects.requireNonNull(managerId, "Manager is required");
        branch.status = Status.ACTIVE;
        branch.createdAt = Objects.requireNonNull(now, "Creation time is required");
        branch.updatedAt = now;
        return branch;
    }

    public static String normalizeCode(String value) {
        String code = requiredText(value, 32, "Branch code");
        if (!CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("Branch code must contain ASCII letters, digits, hyphens or underscores");
        }
        return code.toUpperCase(Locale.ROOT);
    }

    public void replaceManager(UUID managerId, Instant now) {
        if (status != Status.ACTIVE) {
            throw new IllegalStateException("Branch must be active for Manager replacement");
        }
        if (Objects.requireNonNull(now).isBefore(updatedAt)) {
            throw new IllegalArgumentException("Branch update cannot precede its last update");
        }
        currentManagerId = Objects.requireNonNull(managerId);
        updatedAt = now;
    }

    public void close(Instant now) {
        if (status != Status.ACTIVE || now.isBefore(updatedAt)) {
            throw new IllegalStateException("An active branch and a current closure time are required");
        }
        status = Status.CLOSED;
        currentManagerId = null;
        updatedAt = now;
    }

    public boolean updateOperationalDetails(OperationalPatch patch, Instant now) {
        String nameValue = patch.name() == null ? name : patch.name();
        String addressValue = patch.address() == null ? address : patch.address();
        if (name.equals(nameValue) && address.equals(addressValue)) {
            return false;
        }
        name = nameValue;
        address = addressValue;
        updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
        return true;
    }

    private static String requiredText(String value, int maxLength, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String text = value.strip();
        if (text.length() > maxLength || text.codePoints().anyMatch(point -> Character.isISOControl(point)
                || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return text;
    }

    private static String operationalText(String value, int maxLength, String field) {
        if (value == null) {
            return null;
        }
        String text = requiredText(value, maxLength, field);
        if (text.codePoints().allMatch(Character::isSpaceChar)) {
            throw new IllegalArgumentException(field + " is required");
        }
        return text;
    }

    public record OperationalPatch(String name, String address) {
        public OperationalPatch {
            if (name == null && address == null) {
                throw new IllegalArgumentException("At least one operational detail is required");
            }
            name = operationalText(name, 150, "Branch name");
            address = operationalText(address, 255, "Branch address");
        }
    }

    public record Details(String branchCode, String name, String address) {
        public Details {
            branchCode = normalizeCode(branchCode);
            name = requiredText(name, 150, "Branch name");
            address = requiredText(address, 255, "Branch address");
        }
    }
}
