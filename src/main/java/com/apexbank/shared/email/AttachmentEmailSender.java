package com.apexbank.shared.email;

/** Local document delivery. Outcomes distinguish a known rejection from uncertain acceptance. */
public interface AttachmentEmailSender {
    boolean available();

    Outcome send(String recipient, String filename, String mediaType, byte[] attachment);

    enum Outcome { ACCEPTED, RETRYABLE_REJECTION, REJECTED, AMBIGUOUS }
}
