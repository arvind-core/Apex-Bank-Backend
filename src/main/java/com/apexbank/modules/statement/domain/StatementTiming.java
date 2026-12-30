package com.apexbank.modules.statement.domain;

public final class StatementTiming {
    public static final int MAINTENANCE_INTERVAL_MILLIS = 60_000;
    public static final int STORAGE_BUDGET_MILLIS = 10_000;
    public static final int MAIL_BUDGET_MILLIS = 35_000;
    public static final int DELIVERY_BUDGET_MILLIS = STORAGE_BUDGET_MILLIS + MAIL_BUDGET_MILLIS;
    public static final int RESEND_ADMISSION_MILLIS = MAINTENANCE_INTERVAL_MILLIS + DELIVERY_BUDGET_MILLIS;

    private StatementTiming() {}
}
