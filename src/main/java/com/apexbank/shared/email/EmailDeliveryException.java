package com.apexbank.shared.email;

import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

public class EmailDeliveryException extends ApexBankException {

    public enum Acceptance { UNKNOWN, RETRYABLE_REFUSAL, REFUSED }

    private final Acceptance acceptance;

    public EmailDeliveryException() {
        this(Acceptance.UNKNOWN);
    }

    public EmailDeliveryException(Acceptance acceptance) {
        super(
                "EMAIL_DELIVERY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Email submission failed."
        );
        this.acceptance = java.util.Objects.requireNonNull(acceptance);
    }

    public Acceptance acceptance() {
        return acceptance;
    }
}
