package com.apexbank.modules.adminaudit.application;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuditCsvTest {
    private static final String HEADER = "auditLogId,actorId,role,branchId,entityType,entityId,action,createdAt\r\n";
    private static final UUID ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final Instant WHEN = Instant.parse("2026-11-24T00:00:00Z");

    @Test
    void utf8MetadataIsEscapedAndFormulaPrefixesAreNeutralized() throws Exception {
        var out = new ByteArrayOutputStream();
        var input = new AuditEvent(ID, null, null, null, "TYPE", " \u0001\u200b=संदर्भ,\"雪\"\r\n",
                " ＋FORMULA", WHEN);
        AuditCsv.write(List.of(input), out);
        assertThat(out.toString(StandardCharsets.UTF_8))
                .isEqualTo(HEADER + "\"" + ID + "\",,,,\"TYPE\",\"' \u0001\u200b=संदर्भ,\"\"雪\"\"\r\n\",\"' ＋FORMULA\",\""
                        + WHEN + "\"\r\n");
    }

    @Test
    void handlesEmptyFilesAndEnforcesFieldRowAndEncodedByteLimits() throws Exception {
        var out = new ByteArrayOutputStream();
        AuditCsv.write(List.of(), out);
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(HEADER);
        assertThat(AuditCsv.fits(List.of())).isTrue();
        assertThat(AuditCsv.fits(List.of(new AuditEvent(ID, null, null, null, "TYPE", "x".repeat(129), "ACTION", WHEN))))
                .isFalse();
        var tiny = new AuditEvent(ID, null, null, null, "TYPE", "key", "ACTION", WHEN);
        assertThat(AuditCsv.fits(Collections.nCopies(5_000, tiny))).isTrue();
        assertThat(AuditCsv.fits(Collections.nCopies(5_001, tiny))).isFalse();
        var wide = new AuditEvent(ID, null, null, null, "𐐀".repeat(100), "𐐀".repeat(128), "𐐀".repeat(100), WHEN);
        assertThat(AuditCsv.fits(Collections.nCopies(5_000, wide))).isFalse();
    }
}
