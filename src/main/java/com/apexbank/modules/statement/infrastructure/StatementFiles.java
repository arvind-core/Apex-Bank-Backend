package com.apexbank.modules.statement.infrastructure;

import com.apexbank.modules.statement.application.GenerateStatement.GenerationFailure;
import com.apexbank.modules.statement.domain.StatementReport;
import com.apexbank.modules.statement.domain.StatementReport.Row;
import com.apexbank.modules.statement.domain.StatementRequest;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.ScratchFile;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

public final class StatementFiles {
    private static final String BANK = "Apex Bank";
    private static final String EMPTY = "No posted account activity matches this range and filters.";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(StatementRequest.BUSINESS_ZONE);
    private static final String[] HEADINGS = {
        "Account", "Posted at (IST)", "Transaction reference", "Type", "Direction",
        "Amount (INR)", "Balance before (INR)", "Balance after (INR)"
    };

    private StatementFiles() {}

    public static byte[] render(StatementReport report, Consumer<Consumer<Row>> rows) {
        var output = new BoundedOutput();
        try {
            switch (report.format()) {
                case CSV -> csv(report, rows, output);
                case PDF -> pdf(report, rows, output);
            }
        } catch (IOException | UncheckedIOException failure) {
            throw new GenerationFailure(Failure.STATEMENT_GENERATION_FAILED);
        }
        return output.bytes.toByteArray();
    }

    private static void csv(StatementReport report, Consumer<Consumer<Row>> rows, OutputStream output) throws IOException {
        for (String line : heading(report)) {
            csvLine(output, line);
        }
        csvLine(output, HEADINGS);
        if (writeRows(rows, row -> csvLine(output, fields(row))) == 0) {
            csvLine(output, EMPTY);
        }
    }

    private static void csvLine(OutputStream output, String... values) throws IOException {
        var line = new StringBuilder();
        for (int column = 0; column < HEADINGS.length; column++) {
            if (column > 0) {
                line.append(',');
            }
            if (column < values.length) {
                line.append(csvCell(values[column]));
            }
        }
        output.write(line.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
    }

    static String csvCell(String text) {
        for (int offset = 0; offset < text.length();) {
            int point = text.codePointAt(offset);
            if ("=+-@＝＋－＠\t\r\n".indexOf(point) >= 0) {
                text = "'" + text;
                break;
            }
            if (!Character.isWhitespace(point) && !Character.isSpaceChar(point) && !Character.isISOControl(point)
                    && Character.getType(point) != Character.FORMAT) {
                break;
            }
            offset += Character.charCount(point);
        }
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static void pdf(StatementReport report, Consumer<Consumer<Row>> rows, OutputStream output) throws IOException {
        try (var document = new PDDocument(() -> new ScratchFile(MemoryUsageSetting.setupMainMemoryOnly(16L * 1024 * 1024)))) {
            try (var pages = new Pages(document, report)) {
                pages.newPage();
                if (writeRows(rows, row -> pages.row(fields(row))) == 0) {
                    pages.text(26, pages.y - 8, 10, EMPTY);
                }
            }
            document.save(output);
        }
    }

    private static int writeRows(Consumer<Consumer<Row>> rows, RowWriter writer) {
        int[] count = {0};
        rows.accept(row -> {
            if (++count[0] > StatementReport.MAX_EFFECTS) {
                throw new GenerationFailure(Failure.STATEMENT_LIMIT_EXCEEDED);
            }
            try {
                writer.write(row);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
        return count[0];
    }

    private static List<String> heading(StatementReport report) {
        return List.of(BANK + " Account Statement",
                "Reporting range: " + report.from() + " inclusive to " + report.until() + " exclusive (Asia/Kolkata)",
                "Cutoff filters posted event timestamps at or before " + time(report.cutoff()),
                "Direction: " + report.direction() + " | Selected accounts: " + report.accountCount());
    }

    private static String[] fields(Row row) {
        return new String[] {row.accountLabel(), time(row.transactionAt()), row.reference(), row.type(), row.direction(),
                money(row.amount()), money(row.previousBalance()), money(row.resultingBalance())};
    }

    private static String time(Instant instant) {
        return TIME.format(instant);
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    @FunctionalInterface
    private interface RowWriter {
        void write(Row row) throws IOException;
    }

    private static final class BoundedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override
        public void write(int value) {
            check(1);
            bytes.write(value);
        }

        @Override
        public void write(byte[] value, int offset, int length) {
            check(length);
            bytes.write(value, offset, length);
        }

        private void check(int length) {
            if (length > StatementReport.MAX_BYTES - bytes.size()) {
                throw new GenerationFailure(Failure.STATEMENT_LIMIT_EXCEEDED);
            }
        }
    }

    private static final class Pages implements AutoCloseable {
        private static final String FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
        private static final int[] WIDTHS = {65, 140, 177, 90, 40, 82, 90, 90};
        private static final float FONT_SIZE = 7.5f;
        private static final float CELL_PADDING = 5;
        private static final int LINE = 11;
        private final PDDocument document;
        private final StatementReport report;
        private final PDType0Font font;
        private PDPageContentStream content;
        private int y;

        Pages(PDDocument document, StatementReport report) throws IOException {
            this.document = document;
            this.report = report;
            try (var resource = PDDocument.class.getResourceAsStream(FONT_RESOURCE)) {
                if (resource == null) {
                    throw new IOException("PDF font resource missing");
                }
                font = PDType0Font.load(document, resource);
            }
        }

        void newPage() throws IOException {
            close();
            var page = new PDPage(new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth()));
            document.addPage(page);
            content = new PDPageContentStream(document, page);
            var heading = heading(report);
            text(26, 558, 15, heading.getFirst());
            y = 539;
            for (String line : heading.subList(1, heading.size())) {
                text(26, y, 9, line);
                y -= 13;
            }
            y -= 8;
            row(HEADINGS);
            text(26, 21, 9, "Page " + document.getNumberOfPages());
        }

        void row(String[] columns) throws IOException {
            int lines = 1;
            var cells = new ArrayList<List<String>>(columns.length);
            for (int column = 0; column < columns.length; column++) {
                var wrapped = wrap(columns[column], WIDTHS[column] - CELL_PADDING);
                cells.add(wrapped);
                lines = Math.max(lines, wrapped.size());
            }
            if (y - lines * LINE < 38) {
                newPage();
            }
            float x = 26;
            for (int column = 0; column < columns.length; column++) {
                int baseline = y;
                for (String line : cells.get(column)) {
                    text(x, baseline, FONT_SIZE, line);
                    baseline -= LINE;
                }
                x += WIDTHS[column];
            }
            y -= lines * LINE + 4;
        }

        private List<String> wrap(String source, float width) throws IOException {
            String value = source.replaceAll("[^ -~]", "?");
            var lines = new ArrayList<String>();
            int start = 0;
            float used = 0;
            for (int end = 0; end < value.length(); end++) {
                float charWidth = font.getStringWidth(value.substring(end, end + 1)) * FONT_SIZE / 1000;
                if (used + charWidth > width) {
                    lines.add(value.substring(start, end));
                    start = end;
                    used = 0;
                }
                used += charWidth;
            }
            lines.add(value.substring(start));
            return lines;
        }

        void text(float x, float baseline, float size, String value) throws IOException {
            content.beginText();
            content.setFont(font, size);
            content.newLineAtOffset(x, baseline);
            content.showText(value);
            content.endText();
        }

        @Override
        public void close() throws IOException {
            if (content != null) {
                var closing = content;
                content = null;
                closing.close();
            }
        }
    }
}
