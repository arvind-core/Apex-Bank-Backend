package com.apexbank.modules.statement.domain;

import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.util.Locale;
import java.util.UUID;

public record StatementObject(UUID id, UUID requestId, Format format, String key, int size, Destination destination,
                              StatementChecksum checksum) {
    public String expectedKey() {
        return "statements/" + id + "." + format.name().toLowerCase(Locale.ROOT);
    }

    public String mediaType() {
        return format == Format.PDF ? "application/pdf" : "text/csv";
    }

    public String filename() {
        return "apex-bank-statement." + format.name().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return "StatementObject[REDACTED]";
    }

    public record Destination(String account, String bucket) {
        @Override
        public String toString() {
            return "StatementStorageDestination[REDACTED]";
        }
    }
}
