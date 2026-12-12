package com.apexbank.modules.auth.domain.identity;

public enum UserRole {
    CUSTOMER,
    MANAGER,
    ADMIN;

    public boolean isEmployee() {
        return this == MANAGER || this == ADMIN;
    }
}