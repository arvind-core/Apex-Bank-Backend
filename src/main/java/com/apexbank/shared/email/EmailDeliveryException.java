package com.apexbank.shared.email;

public class EmailDeliveryException extends RuntimeException {

    public EmailDeliveryException() {
        super("Email submission failed.");
    }
}