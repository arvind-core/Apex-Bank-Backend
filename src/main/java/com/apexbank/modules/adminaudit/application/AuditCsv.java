package com.apexbank.modules.adminaudit.application;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

final class AuditCsv {
    static final int MAX_ROWS = 5_000;
    private static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final byte[] HEADER = ("auditLogId,actorId,role,branchId,entityType,entityId,action,createdAt\r\n")
            .getBytes(StandardCharsets.UTF_8);

    private AuditCsv() {}

    static boolean fits(List<AuditEvent> events) {
        if (events.size() > MAX_ROWS) {
            return false;
        }
        long bytes = HEADER.length;
        for (AuditEvent event : events) {
            if (!fitsField(event.entityType(), 100) || !fitsField(event.entityId(), 128)
                    || !fitsField(event.action(), 100) || !fitsField(event.role(), 32)) {
                return false;
            }
            bytes += row(event).length;
            if (bytes > MAX_BYTES) {
                return false;
            }
        }
        return true;
    }

    static void write(List<AuditEvent> events, OutputStream output) throws IOException {
        output.write(HEADER);
        for (AuditEvent event : events) {
            output.write(row(event));
        }
    }

    private static boolean fitsField(String field, int max) {
        return field == null || field.codePointCount(0, field.length()) <= max;
    }

    private static byte[] row(AuditEvent event) {
        String fields = String.join(",", cell(event.auditLogId()), cell(event.actorId()), cell(event.role()),
                cell(event.branchId()), cell(event.entityType()), cell(event.entityId()), cell(event.action()),
                cell(event.createdAt()));
        return (fields + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String cell(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (needsFormulaPrefix(text)) {
            text = "'" + text;
        }
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static boolean needsFormulaPrefix(String text) {
        for (int offset = 0; offset < text.length();) {
            int point = text.codePointAt(offset);
            if ("=+-@＝＋－＠\t\r\n".indexOf(point) >= 0) {
                return true;
            }
            if (!Character.isWhitespace(point) && !Character.isSpaceChar(point) && !Character.isISOControl(point)
                    && Character.getType(point) != Character.FORMAT) {
                return false;
            }
            offset += Character.charCount(point);
        }
        return false;
    }
}
