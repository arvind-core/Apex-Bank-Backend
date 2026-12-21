package com.apexbank.modules.notification.application;

import com.apexbank.shared.notification.NotificationType;

public record NotificationText(String category, NotificationInbox.Priority priority, String title, String body, String link) {
    public static NotificationText forType(NotificationType type) {
        return switch (type) {
            case PASSWORD_CHANGED -> security("Password changed", "Your banking password was changed.");
            case UPI_PIN_CHANGED -> security("UPI PIN updated", "Your UPI PIN was updated.");
            case EMAIL_CHANGED -> security("Email changed", "The email address for your banking profile was changed.");
            case MOBILE_CHANGED -> security("Mobile number changed", "The mobile number for your banking profile was changed.");
            case PROFILE_CHANGED -> security("Profile changed", "Your banking profile settings were updated.");
            case PROFILE_REQUEST_DECIDED -> security("Profile request reviewed", "A decision is available for your profile change request.");
            case TELEGRAM_LINKED -> security("Telegram linked", "Your Telegram connection was confirmed.");
            case TELEGRAM_UNLINKED -> security("Telegram unlinked", "The Telegram connection for your profile was removed.");
            case ACCOUNT_SUSPENDED -> financial("Account suspended", "An account was suspended. Sign in to review its status.", "/accounts");
            case ACCOUNT_REACTIVATED -> financial("Account reactivated", "An account was reactivated.", "/accounts");
            case ACCOUNT_CLOSURE_DECIDED -> financial("Account closure reviewed", "A decision is available for your account closure request.", "/accounts");
            case ACCOUNT_CLOSURE_COMPLETED -> financial("Account closure completed", "An account was closed.", "/accounts");
            case TRANSACTION_SUCCESS -> financial("Transfer completed", "A transfer involving your account was completed.", "/accounts");
            case TRANSACTION_FAILED -> financial("Transfer failed", "Your transfer could not be completed.", "/accounts");
            case MONEY_REQUEST_CREATED -> financial("Money request received", "You received a new money request.", "/money-requests");
            case MONEY_REQUEST_RESOLVED -> financial("Money request updated", "A money request was resolved.", "/money-requests");
            case MONEY_REQUEST_RECIPIENT_INVALID -> financial("Money request receiving address changed",
                    "The receiving UPI ID or phone-based address changed or was deleted. Use the current address for a new request.",
                    "/money-requests");
            case SCHEDULE_CREATED -> financial("Payment scheduled", "Your scheduled payment was created.", "/scheduled-payments");
            case SCHEDULE_SUCCEEDED -> financial("Scheduled payment completed", "Your scheduled payment was completed.", "/scheduled-payments");
            case SCHEDULE_FAILED -> financial("Scheduled payment failed", "Your scheduled payment could not be completed.", "/scheduled-payments");
            case SCHEDULE_MISSED -> financial("Scheduled payment missed", "The execution window ended before your scheduled payment could complete.", "/scheduled-payments");
            case SCHEDULE_RECIPIENT_INVALID -> financial("Scheduled recipient changed",
                    "The saved recipient UPI ID or phone-based address may have been changed or deleted. Check the current address before scheduling again.",
                    "/scheduled-payments");
            case SCHEDULE_REMOVED -> financial("Scheduled payment removed", "A future payment instruction was removed.", "/scheduled-payments");
            case CARD_PURCHASE_SUCCEEDED -> financial("Card purchase completed", "A card purchase was completed.", "/cards");
            case CARD_PURCHASE_FAILED -> financial("Card purchase failed", "A card purchase could not be completed.", "/cards");
            case CARD_PAYMENT_SUCCEEDED -> financial("Card payment completed", "A credit card payment was completed.", "/cards");
            case CARD_PAYMENT_FAILED -> financial("Card payment failed", "A credit card payment could not be completed.", "/cards");
            case CARD_PAYMENT_OVERDUE -> financial("Card payment overdue", "The minimum payment for a credit card statement was missed.", "/cards");
            case CARD_PAYMENT_SOURCE_UNAVAILABLE -> financial("Card payment source unavailable",
                    "The automatic payment source could not be used. Sign in to review your payment options.", "/cards");
            case LOAN_PAYMENT_SUCCEEDED -> financial("Loan payment completed", "A loan payment was completed.", "/loans");
            case LOAN_PAYMENT_FAILED -> financial("Loan payment failed", "A loan payment could not be completed.", "/loans");
            case LOAN_PAYMENT_OVERDUE -> financial("Loan installment overdue", "A loan installment passed its payment deadline.", "/loans");
            case LOAN_COLLECTION_FAILED -> financial("Automatic loan collection failed", "An automatic loan payment could not be collected.", "/loans");
            case LOAN_OFFER_REVISED -> financial("Loan offer revised", "A revised loan offer is available to review.", "/loans");
            case LOAN_APPLICATION_DECIDED -> financial("Loan application reviewed", "A decision is available for your loan application.", "/loans");
            case BRANCH_TRANSFER_DECIDED -> financial("Branch transfer reviewed", "A decision is available for your branch transfer request.", "/accounts");
            case BRANCH_TRANSFER_COMPLETED -> financial("Branch transfer completed", "Your account branch transfer was completed.", "/accounts");
            case BRANCH_TRANSFER_FAILED -> financial("Branch transfer failed", "An account branch transfer could not be completed.", "/accounts");
            case FUNDING_REQUEST_PENDING -> financial("Branch funding requested", "A branch funding request is awaiting review.", null);
            case FUNDING_REQUEST_RESOLVED -> financial("Branch funding reviewed", "A branch funding request was resolved.", null);
        };
    }

    private static NotificationText security(String title, String body) {
        return new NotificationText("SECURITY", NotificationInbox.Priority.HIGH, title, body, "/profile");
    }

    private static NotificationText financial(String title, String body, String link) {
        return new NotificationText("FINANCIAL", NotificationInbox.Priority.HIGH, title, body, link);
    }
}
