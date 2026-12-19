package com.apexbank.modules.auth.application.identity;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import org.hibernate.exception.ConstraintViolationException;

/** Identifies PostgreSQL uniqueness failures through Spring and Hibernate wrappers. */
public final class IdentityUniqueConstraint {
    public static final String CUSTOMER_EMAIL = "uk_customer_email_lower";
    public static final String CUSTOMER_PHONE = "uk_customer_phone_number";

    private IdentityUniqueConstraint() {}

    public static Optional<String> violatedBy(Throwable failure) {
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (var cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation && "23505".equals(violation.getSQLState())
                    && violation.getConstraintName() != null) {
                return Optional.of(violation.getConstraintName());
            }
        }
        return Optional.empty();
    }
}
