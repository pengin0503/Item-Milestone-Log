package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PR-4 F-150-99/F-150-101: matrix headers and TSV delimiter keep RFC 4180/BOM/CRLF rules. */
class CsvMatrixRendererTest {
    @Test
    void rendersDynamicHeadersWithEscapingAndFormulaMitigation() {
        String csv = CsvExportRenderer.renderMatrix(
                List.of("player_uuid", "player_name", "preset|one", "=bad"),
                List.of(List.of("uuid", "Al|ice", "3/4", "0/2")), ',');
        assertTrue(csv.startsWith("\uFEFF"), csv);
        String[] lines = csv.split("\r\n", -1);
        assertEquals(3, lines.length);
        assertEquals("", lines[2]);
        assertEquals("\uFEFFplayer_uuid,player_name,preset|one,'=bad", lines[0]);
        assertEquals("uuid,Al|ice,3/4,0/2", lines[1]);
    }

    @Test
    void tsvKeepsDefaultCsvBytesUnchanged() {
        CsvExportRenderer.Row row = new CsvExportRenderer.Row(
                "uuid", "Alice", "minecraft:diamond", 1, "Diamond", 1, "0h 00m 01s",
                1L, 100L, "2026-11-24", false, "now", "UTC", "");
        String csv = CsvExportRenderer.render(List.of(row));
        String tsv = CsvExportRenderer.render(List.of(row), '\t');
        assertEquals("\uFEFF" + CsvExportRenderer.HEADER_LINE + "\r\n",
                CsvExportRenderer.render(List.of(), CsvExportRenderer.COMMA));
        assertTrue(tsv.startsWith("\uFEFF" + CsvExportRenderer.headerLine('\t') + "\r\n"), tsv);
        assertTrue(tsv.contains("minecraft:diamond\t1\tDiamond\t1\t"));
        assertFalse(tsv.contains("uuid,Alice"));
        assertEquals(csv, new String(CsvExportRenderer.renderUtf8Bytes(List.of(row)), StandardCharsets.UTF_8));
        assertEquals(tsv, new String(CsvExportRenderer.renderUtf8Bytes(List.of(row), '\t'),
                StandardCharsets.UTF_8));
    }
}
