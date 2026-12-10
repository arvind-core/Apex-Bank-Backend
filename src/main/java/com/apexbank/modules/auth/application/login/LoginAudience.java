package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserRole;

/** Selected by the trusted entry point before any account lookup. */
enum LoginAudience {
    CUSTOMER,
    EMPLOYEE;

    boolean permits(UserRole role) {
        return switch (this) {
            case CUSTOMER -> role == UserRole.CUSTOMER;
            case EMPLOYEE -> role == UserRole.MANAGER || role == UserRole.ADMIN;
        };
    }
}
