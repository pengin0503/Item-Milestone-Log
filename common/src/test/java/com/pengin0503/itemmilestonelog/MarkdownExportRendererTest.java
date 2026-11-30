package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PR-4 F-150-97: Markdown escaping, shared headers and shared option order. */
class MarkdownExportRendererTest {
    private static HtmlExportRenderer.RecordRow row(String itemName) {
        return new HtmlExportRenderer.RecordRow(itemName, "minecraft:diamond", 64,
                "1h 00m 00s", "Day 2", "2026-11-24", true);
    }

    @Test
    void escapesPipesBackticksAndLineBreaksInNames() {
        String escaped = TextEscaping.escapeMarkdownTableField("Al|ice`x\r\nnext\\end");
        assertEquals("Al\\|ice\\`x next\\\\end", escaped);
        assertEquals("", TextEscaping.escapeMarkdownTableField(null));
    }

    @Test
    void rendersEscapedPlayerNameAndSharedOptionOrder() {
        HtmlExportRenderer.PlayerReport report = new HtmlExportRenderer.PlayerReport(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                "Al|ice`",
                new HtmlExportRenderer.CompletionSummary(3, 4, 3),
                List.of(row("dia|mond`")));
        String md = MarkdownExportRenderer.render(report, Instant.parse("2026-11-24T00:00:00Z"),
                ZoneOffset.UTC, new ExportOptions(7, true, true, "pretty"),
                HtmlExportRenderer.DEFAULT_LABEL_PROVIDER);
        assertTrue(md.startsWith("# Item Milestone Log"), md);
        assertTrue(md.contains("Generated: 2026-11-24 00:00:00"), md);
        int since = md.indexOf("Since days: 7");
        int anon = md.indexOf("Anonymized: true");
        int snapshot = md.indexOf("Snapshot: true");
        assertTrue(since >= 0 && anon > since && snapshot > anon, "shared option order: " + md);
        assertTrue(md.contains("## Al\\|ice\\`"), md);
        assertTrue(md.contains("| dia\\|mond\\` | minecraft:diamond | 64 |"), md);
        assertTrue(md.contains("| Item | Item ID | Qty |"), md);
        assertTrue(md.contains("World First"), md);
    }

    @Test
    void rendersEmptyAllPlayersDocumentWithoutRows() {
        String md = MarkdownExportRenderer.renderAll(List.of(), Instant.parse("2026-11-24T00:00:00Z"),
                ZoneOffset.UTC);
        assertTrue(md.contains("All Players"), md);
        assertTrue(md.contains("_No player milestone data recorded yet._"), md);
        assertFalse(md.contains("| Item |"), md);
    }
}
