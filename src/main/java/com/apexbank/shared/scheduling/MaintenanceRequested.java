package com.apexbank.shared.scheduling;

import java.util.function.IntSupplier;
import org.springframework.core.env.Environment;

public record MaintenanceRequested(Kind kind, IntSupplier remaining) {
    public static final int MIN_MILLIS = 45_000;

    public boolean canStart() {
        return !Thread.currentThread().isInterrupted() && remaining.getAsInt() >= MIN_MILLIS;
    }

    public static boolean customerRecoveryEnabled(Environment env) {
        return env.getProperty("apexbank.auth.recovery.worker-enabled", Boolean.class, true);
    }

    public static boolean employeeRecoveryEnabled(Environment env) {
        return env.getProperty("apexbank.auth.employee-recovery.worker-enabled", Boolean.class, true);
    }

    public enum Kind {
        PROFILE_PHOTO_CLEANUP("apexbank.customer.profile.photo-cleanup-enabled"),
        ACCOUNT_EXPIRY(""),
        DEBIT_CARD_EXPIRY(""),
        AUDIT_EXPORT("apexbank.audit.export-worker-enabled"),
        RECOVERY_EMAIL(""),
        MANAGER_DEACTIVATION(""),
        LOAN_APPLICATION_EXPIRY(""),
        PROFILE_CHANGE_EXPIRY(""),
        NOTIFICATION_CLEANUP("apexbank.notification.cleanup-enabled"),
        NOTIFICATION_RECONCILIATION("apexbank.notification.reconciliation-enabled"),
        NOTIFICATION_PUBLICATION("apexbank.notification.aws.publisher-enabled"),
        TELEGRAM_PUBLICATION("apexbank.notification.aws.publisher-enabled");

        private final String flag;

        Kind(String flag) {
            this.flag = flag;
        }

        public boolean enabled(Environment environment) {
            return Production.job(environment, name())
                    && (this != PROFILE_CHANGE_EXPIRY || !RequestCleanupActivation.enabled(environment))
                    && (flag.isEmpty() || environment.getProperty(flag, Boolean.class, false))
                    && (this != TELEGRAM_PUBLICATION || environment.getProperty(
                            "apexbank.notification.telegram-delivery-enabled", Boolean.class, false));
        }
    }
}
