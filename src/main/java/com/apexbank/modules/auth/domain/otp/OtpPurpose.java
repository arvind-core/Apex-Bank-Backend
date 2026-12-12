package com.apexbank.modules.auth.domain.otp;

public enum OtpPurpose {
    REGISTER_CUSTOMER,
    FORGOT_USER_ID,
    FORGOT_PASSWORD,
    LOGIN,
    CHANGE_PASSWORD,
    CUSTOMER_PHONE_NUMBER_CHANGE,
    CUSTOMER_EMAIL_CHANGE_CURRENT,
    CUSTOMER_EMAIL_CHANGE_NEW,
    UPI_TRANSFER,
    TELEGRAM_UNLINK,
    ADMIN_CREATE_MANAGER,
    ADMIN_CREATE_ADMIN,
    ADMIN_REISSUE_INVITATION,
    EMPLOYEE_CHANGE_PASSWORD,
    CUSTOMER_ACCOUNT_SUSPENSION,
    CUSTOMER_ACCOUNT_REACTIVATION,
    CUSTOMER_TRANSFER_AUTHORIZATION,
    CUSTOMER_BENEFICIARY_CREATION;

    public boolean isCustomerBoundAction() {
        return isCustomerAccountAction() || this == CUSTOMER_TRANSFER_AUTHORIZATION || this == CUSTOMER_BENEFICIARY_CREATION;
    }

    public boolean isCustomerAccountAction() {
        return this == CUSTOMER_ACCOUNT_SUSPENSION || this == CUSTOMER_ACCOUNT_REACTIVATION;
    }

    public boolean isProvisioningStepUp() {
        return this == ADMIN_CREATE_MANAGER || this == ADMIN_CREATE_ADMIN || this == ADMIN_REISSUE_INVITATION;
    }
}
