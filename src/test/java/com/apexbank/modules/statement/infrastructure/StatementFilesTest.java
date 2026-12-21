package com.apexbank.modules.statement.infrastructure;

import com.apexbank.modules.statement.application.GenerateStatement.GenerationFailure;
import com.apexbank.modules.statement.domain.StatementReport;
import com.apexbank.modules.statement.domain.StatementReport.Row;
import com.apexbank.modules.statement.domain.StatementRequest.Direction;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StatementFilesTest {
    private static final Instant AT = Instant.parse("2026-07-14T10:00:00.123456Z");

    @Test
    void emitsEscapedUtf8CsvWithSpreadsheetProtectionAndExactAmounts() {
        byte[] bytes = StatementFiles.render(report(Format.CSV), sink -> sink.accept(row("  ＝sum(\"₹,1\")", 1)));
        String csv = new String(bytes, StandardCharsets.UTF_8);
        assertThat(csv).contains("Apex Bank Account Statement", "2026-07-14T15:30:00.123456+05:30",
                "\"'  ＝sum(\"\"₹,1\"\")\"", "\"0.01\",\"12345678901234567.00\",\"12345678901234567.01\"");
        assertThat(csv.replace("\r\n", "")).doesNotContain("\n");
        assertThat(StatementFiles.csvCell("\tfoo")).isEqualTo("\"'\tfoo\"");
    }

    @Test
    void paginatesWithRepeatedHeadingsAndDistinguishesCollidingMaskedLabels() throws Exception {
        byte[] bytes = StatementFiles.render(report(Format.PDF), sink ->
                IntStream.rangeClosed(1, 51).forEach(n -> sink.accept(row("TX-FIXTURE-" + n, n))));
        try (var document = Loader.loadPDF(bytes)) {
            assertThat(document.getNumberOfPages()).isGreaterThan(1);
            var stripper = new PDFTextStripper();
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                assertThat(stripper.getText(document)).contains("Apex Bank Account Statement", "Balance after (INR)", "Page " + page);
            }
            stripper.setStartPage(1);
            stripper.setEndPage(document.getNumberOfPages());
            assertThat(stripper.getText(document)).contains("A1 ****1234", "A2 ****1234",
                    "TX-FIXTURE-1", "TX-FIXTURE-51", "12345678901234567.01");
        }
        try (var document = Loader.loadPDF(StatementFiles.render(report(Format.PDF), sink -> {}))) {
            assertThat(new PDFTextStripper().getText(document)).contains("No posted account activity matches");
        }
    }

    @ParameterizedTest
    @EnumSource(Format.class)
    void detectsTheNextEffectWithoutReturningAPartialFile(Format format) {
        Row row = row("TX-1", 1);
        assertThatThrownBy(() -> StatementFiles.render(report(format), sink ->
                IntStream.rangeClosed(1, StatementReport.MAX_EFFECTS + 1).forEach(n -> sink.accept(row))))
                .isInstanceOfSatisfying(GenerationFailure.class,
                        error -> assertThat(error.failure()).isEqualTo(Failure.STATEMENT_LIMIT_EXCEEDED));
    }

    @Test
    void rejectsCsvBytesBeyondTheFileBudgetEvenBelowTheEffectLimit() {
        Row oversized = row("X".repeat(StatementReport.MAX_BYTES), 1);
        assertThatThrownBy(() -> StatementFiles.render(report(Format.CSV), sink -> sink.accept(oversized)))
                .isInstanceOfSatisfying(GenerationFailure.class,
                        error -> assertThat(error.failure()).isEqualTo(Failure.STATEMENT_LIMIT_EXCEEDED));
    }

    private static StatementReport report(Format format) {
        return new StatementReport(UUID.randomUUID(), format, LocalDate.of(2026, 7, 14),
                LocalDate.of(2026, 7, 15), AT, Direction.ALL, 51);
    }

    private static Row row(String reference, int index) {
        return new Row("A" + index + " ****1234", AT, reference, "ACCOUNT_INITIAL_FUNDING", "CREDIT",
                new BigDecimal("0.01"), new BigDecimal("12345678901234567.00"), new BigDecimal("12345678901234567.01"));
    }
}
