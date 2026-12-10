package com.apexbank.modules.auth.application.registration;

public final class RegistrationTestAccess {

    private RegistrationTestAccess() {
    }

    public static Class<?> identityValidatorType() {

        return RegistrationIdentityValidator.class;
    }
}