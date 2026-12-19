package com.apexbank.modules.customer.domain.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "customer")
@DynamicUpdate
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Customer {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(
            name = "user_account_id",
            nullable = false,
            unique = true,
            updatable = false
    )
    private UUID userAccountId;

    @Column(name = "full_name", nullable = false, length = 150)
    private String fullName;

    @Column(name = "date_of_birth", nullable = false)
    private LocalDate dateOfBirth;

    @Column(name = "email", nullable = false, length = 254)
    private String email;

    @Column(
            name = "phone_number",
            nullable = false,
            unique = true,
            columnDefinition = "TEXT"
    )
    private String phoneNumber;

    @Embedded
    private CustomerAddress address;

    @Column(name = "telegram_chat_id", unique = true)
    private Long telegramChatId;

    @Column(
            name = "profile_photo_object_key",
            columnDefinition = "TEXT"
    )
    private String profilePhotoObjectKey;

    @Column(name = "nickname", length = 150)
    private String nickname;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    private Customer(
            UUID userAccountId,
            String fullName,
            LocalDate dateOfBirth,
            String email,
            String phoneNumber,
            CustomerAddress address,
            String nickname,
            Instant now
    ) {
        this.userAccountId = Objects.requireNonNull(
                userAccountId,
                "userAccountId must not be null"
        );

        Instant timestamp = Objects.requireNonNull(
                now, "now must not be null"
        );

        this.fullName = normalizeFullName(fullName);

        this.dateOfBirth = validateDateOfBirth(
                dateOfBirth, timestamp
        );

        this.email = normalizeEmail(email);
        this.phoneNumber = validatePhoneNumber(phoneNumber);

        this.address = Objects.requireNonNull(
                address, "address must not be null"
        );

        this.nickname = normalizeNickname(nickname);

        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public static Customer create(
            UUID userAccountId,
            String fullName,
            LocalDate dateOfBirth,
            String email,
            String phoneNumber,
            CustomerAddress address,
            String nickname,
            Instant now
    ) {
        return new Customer(
                userAccountId,
                fullName,
                dateOfBirth,
                email,
                phoneNumber,
                address,
                nickname,
                now
        );
    }

    public static String normalizeFullName(String fullName) {

        return CustomerProfileValues.requiredText(
                fullName,
                150,
                "fullName"
        );
    }

    public static String normalizeNickname(String nickname) {
        String normalized = CustomerProfileValues.optionalText(nickname, 150, "nickname");
        if (normalized != null && (normalized.codePoints().allMatch(
                codePoint -> Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint))
                || normalized.codePoints().anyMatch(
                        codePoint -> codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw new IllegalArgumentException("Invalid customer profile field: nickname");
        }
        return normalized;
    }

    public void changeNickname(String nickname, Instant now) {
        String normalized = normalizeNickname(nickname);
        if (Objects.equals(this.nickname, normalized)) {
            return;
        }

        Instant timestamp = Objects.requireNonNull(now, "now must not be null");
        this.updatedAt = timestamp.isAfter(updatedAt) ? timestamp : updatedAt;
        this.nickname = normalized;
    }

    public void applyReviewedProfile(String fullName, CustomerAddress address, Instant now) {
        if (fullName != null) {
            this.fullName = normalizeFullName(fullName);
        }
        if (address != null) {
            this.address = address;
        }
        this.updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
    }

    public void replaceMobileNumber(String mobileNumber, Instant now) {
        this.phoneNumber = validatePhoneNumber(mobileNumber);
        this.updatedAt = now.isAfter(updatedAt) ? now : updatedAt;
    }

    public void replacePrimaryEmail(String email, Instant now) {
        String normalized = normalizeEmail(email);
        if (this.email.equals(normalized)) {
            return;
        }
        Instant timestamp = Objects.requireNonNull(now, "now must not be null");
        this.updatedAt = timestamp.isAfter(updatedAt) ? timestamp : updatedAt;
        this.email = normalized;
    }

    public static String normalizeEmail(String email) {
        return CustomerProfileValues.normalizeEmail(email);
    }

    public static String validatePhoneNumber(String phoneNumber) {
        return CustomerProfileValues.validatePhoneNumber(phoneNumber);
    }

    public static LocalDate validateDateOfBirth(
            LocalDate dateOfBirth,
            Instant now
    ) {
        Objects.requireNonNull(
                dateOfBirth,
                "dateOfBirth must not be null"
        );

        LocalDate currentDate = now
                .atOffset(ZoneOffset.UTC)
                .toLocalDate();

        if (dateOfBirth.isAfter(currentDate)) {
            throw new IllegalArgumentException(
                    "dateOfBirth must not be in the future"
            );
        }

        return dateOfBirth;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }

        if (!(other instanceof Customer customer)) {
            return false;
        }

        return id != null && id.equals(customer.getId());
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}