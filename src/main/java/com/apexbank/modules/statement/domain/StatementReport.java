package com.apexbank.modules.statement.domain;

import com.apexbank.modules.statement.domain.StatementRequest.Direction;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record StatementReport(UUID requestId, Format format, LocalDate from, LocalDate until, Instant cutoff,
                              Direction direction, int accountCount) {
    public static final int MAX_EFFECTS = 5_000;
    public static final int MAX_BYTES = 4 * 1024 * 1024;

    public record Row(String accountLabel, Instant transactionAt, String reference, String type, String direction,
                      BigDecimal amount, BigDecimal previousBalance, BigDecimal resultingBalance) {
        @Override public String toString() { return "StatementRow[REDACTED]"; }
    }
}
