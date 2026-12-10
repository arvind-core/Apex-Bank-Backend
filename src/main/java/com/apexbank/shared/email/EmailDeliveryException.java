package com.apexbank.shared.email;

import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

public class EmailDeliveryException extends ApexBankException {

    public EmailDeliveryException() {
        super(
                "EMAIL_DELIVERY_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "Email submission failed."
        );
    }
}
