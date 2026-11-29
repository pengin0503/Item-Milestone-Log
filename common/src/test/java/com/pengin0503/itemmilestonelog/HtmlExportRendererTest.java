package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlExportRendererTest {
    @Test
    void computesCompletionAcrossPersonalAndDefaultTargets() {
        HtmlExportRenderer.CompletionSummary empty = HtmlExportRenderer.computeCompletion(
                List.of(), List.of(), Set.of());
        assertEquals(0, empty.completedTargets());
        assertEquals(0, empty.totalTargets());
        assertEquals(0, empty.totalRecords());
        assertEquals(0.0, empty.percentage(), 1e-9);
        assertEquals(0, empty.floorPercent());
        assertEquals("0 / 0 (\u2014)", empty.formatSummary());

        // Overlapping personal and default targets are deduplicated; records outside effective targets
        // count toward totalRecords without inflating completedTargets above totalTargets.
        HtmlExportRenderer.CompletionSummary partial = HtmlExportRenderer.computeCompletion(
                List.of("minecraft:diamond", "minecraft:emerald", "minecraft:iron_ingot"),
                List.of("minecraft:diamond", "minecraft:netherite_ingot"),
                Set.of("minecraft:diamond", "minecraft:netherite_ingot", "minecraft:gold_ingot"));
        assertEquals(2, partial.completedTargets());
        assertEquals(4, partial.totalTargets());
        assertEquals(3, partial.totalRecords());
        assertEquals(50.0, partial.percentage(), 1e-9);
        assertEquals(50, partial.floorPercent());
        assertEquals("2 / 4 (50.0%)", partial.formatSummary());

        HtmlExportRenderer.CompletionSummary full = HtmlExportRenderer.computeCompletion(
                List.of("minecraft:diamond"),
                List.of("minecraft:emerald"),
                Set.of("minecraft:diamond", "minecraft:emerald"));
        assertEquals(2, full.completedTargets());
        assertEquals(2, full.totalTargets());
        assertEquals(100.0, full.percentage(), 1e-9);
        assertEquals(100, full.floorPercent());
        assertEquals("2 / 2 (100.0%)", full.formatSummary());

        // Null collections are handled safely.
        HtmlExportRenderer.CompletionSummary nulls = HtmlExportRenderer.computeCompletion(null, null, null);
        assertEquals(0, nulls.completedTargets());
        assertEquals(0, nulls.totalTargets());
        assertEquals(0, nulls.totalRecords());
    }

    @Test
    void formatsGenerationTimestampUsingDisplayTimeZone() {
        Instant instant = Instant.parse("2026-11-24T00:15:30Z");
        assertEquals("2026-11-24 00:15:30 UTC",
                HtmlExportRenderer.formatGeneratedAt(instant, ZoneId.of("UTC")));
        assertEquals("2026-11-24 09:15:30 Asia/Tokyo",
                HtmlExportRenderer.formatGeneratedAt(instant, ZoneId.of("Asia/Tokyo")));
        assertEquals("2026-11-23 19:15:30 -05:00",
                HtmlExportRenderer.formatGeneratedAt(instant, ZoneId.of("-05:00")));
    }

    @Test
    void rendersStandaloneSinglePlayerHtmlWithEscapingAndUnresolvableItems() {
        UUID uuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        HtmlExportRenderer.PlayerReport report = new HtmlExportRenderer.PlayerReport(
                uuid,
                "<Alice & \"Bob\" 'Evil'>",
                new HtmlExportRenderer.CompletionSummary(2, 3, 2),
                List.of(
                        new HtmlExportRenderer.RecordRow(
                                "Diamond <Sparkle> & 'Gem'",
                                "minecraft:diamond",
                                64,
                                "1h 02m 03s",
                                "Day 5",
                                "2026-11-24",
                                true),
                        new HtmlExportRenderer.RecordRow(
                                "",
                                "removedmod:ancient_relic",
                                1,
                                "2h 00m 00s",
                                "",
                                "",
                                false)
                )
        );

        String html = HtmlExportRenderer.renderSinglePlayer(
                report, Instant.parse("2026-11-24T12:34:56Z"), ZoneId.of("UTC"));

        // Standalone constraints: UTF-8, inline CSS, no JS, no external resources.
        assertTrue(html.startsWith("<!DOCTYPE html>"));
        assertTrue(html.contains("<meta charset=\"utf-8\">"));
        assertTrue(html.contains("<style>"));
        assertFalse(html.toLowerCase().contains("<script"));
        assertFalse(html.contains("http://"));
        assertFalse(html.contains("https://"));

        // Escaped player name and item name.
        assertTrue(html.contains("&lt;Alice &amp; &quot;Bob&quot; &#39;Evil&#39;&gt;"));
        assertFalse(html.contains("<Alice"));
        assertTrue(html.contains("Diamond &lt;Sparkle&gt; &amp; &#39;Gem&#39;"));
        assertFalse(html.contains("<Sparkle>"));

        // Timestamp, completion summary, count, playtime, Day, date, world-first mark.
        assertTrue(html.contains("2026-11-24 12:34:56 UTC"));
        assertTrue(html.contains("2 / 3 (66.7%)"));
        assertTrue(html.contains("<code>minecraft:diamond</code>"));
        assertTrue(html.contains(">64<"));
        assertTrue(html.contains("1h 02m 03s"));
        assertTrue(html.contains("Day 5"));
        assertTrue(html.contains("2026-11-24"));
        assertTrue(html.contains("&#9733; World First"));

        // Unresolvable item shows ID only (not duplicated as the item name).
        assertTrue(html.contains("<code>removedmod:ancient_relic</code>"));
        assertEquals(1, countOccurrences(html, "removedmod:ancient_relic"));
    }

    @Test
    void rendersAllPlayersHtmlWithSafeAnchorsAndEmptyState() {
        String emptyHtml = HtmlExportRenderer.renderAllPlayers(
                List.of(), Instant.parse("2026-11-24T00:00:00Z"), ZoneId.of("UTC"));
        assertTrue(emptyHtml.contains("<meta charset=\"utf-8\">"));
        assertTrue(emptyHtml.contains("No player milestone data recorded yet."));
        assertFalse(emptyHtml.toLowerCase().contains("<script"));

        UUID aliceId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID bobId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        List<HtmlExportRenderer.PlayerReport> reports = List.of(
                new HtmlExportRenderer.PlayerReport(
                        aliceId,
                        "Alice<1>",
                        new HtmlExportRenderer.CompletionSummary(1, 2, 1),
                        List.of(new HtmlExportRenderer.RecordRow(
                                "Diamond", "minecraft:diamond", 1, "0h 10m 00s", "Day 1", "2026-11-24", true))),
                new HtmlExportRenderer.PlayerReport(
                        bobId,
                        "Bob&Co",
                        new HtmlExportRenderer.CompletionSummary(0, 2, 0),
                        List.of())
        );

        String html = HtmlExportRenderer.renderAllPlayers(
                reports, Instant.parse("2026-11-24T00:00:00Z"), ZoneId.of("Asia/Tokyo"));

        assertTrue(html.contains("2026-11-24 09:00:00 Asia/Tokyo"));
        assertTrue(html.contains("Players: 2"));
        assertTrue(html.contains("Total records: 1"));
        assertTrue(html.contains("href=\"#player-0\""));
        assertTrue(html.contains("href=\"#player-1\""));
        assertTrue(html.contains("id=\"player-0\""));
        assertTrue(html.contains("id=\"player-1\""));
        assertTrue(html.contains("Alice&lt;1&gt;"));
        assertTrue(html.contains("Bob&amp;Co"));
        assertTrue(html.contains("No milestones recorded yet."));
        assertFalse(html.toLowerCase().contains("<script"));
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @Test
    void renderAllPlayersCountsAndTocIgnoreNullReports() {
        UUID aliceId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        HtmlExportRenderer.PlayerReport alice = new HtmlExportRenderer.PlayerReport(
                aliceId,
                "Alice",
                new HtmlExportRenderer.CompletionSummary(1, 1, 1),
                List.of(new HtmlExportRenderer.RecordRow(
                        "Diamond", "minecraft:diamond", 1, "0h 10m 00s", "Day 1", "2026-11-24", false)));

        String html = HtmlExportRenderer.renderAllPlayers(
                java.util.Arrays.asList(alice, null),
                Instant.parse("2026-11-24T00:00:00Z"),
                ZoneId.of("UTC"));

        assertTrue(html.contains("Players: 1"));
        assertTrue(html.contains("Total records: 1"));
        assertFalse(html.contains("aria-label=\"Players\""));
        assertTrue(html.contains("id=\"player-0\""));
    }

    private static HtmlExportRenderer.PlayerReport sampleReport(int completed, int total, boolean worldFirst) {
        return new HtmlExportRenderer.PlayerReport(
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                "Alice",
                new HtmlExportRenderer.CompletionSummary(completed, total, 1),
                List.of(new HtmlExportRenderer.RecordRow(
                        "Diamond", "minecraft:diamond", 1, "0h 10m 00s", "Day 1", "2026-11-24", worldFirst)));
    }

    @Test
    void appendsExpressivenessAndPrintCssInOneBlockWithoutScriptsOrUrls() {
        Instant now = Instant.parse("2026-11-24T12:34:56Z");
        String partial = HtmlExportRenderer.renderSinglePlayer(
                sampleReport(1, 2, false), now, ZoneId.of("UTC"));
        String complete = HtmlExportRenderer.renderSinglePlayer(
                sampleReport(2, 2, false), now, ZoneId.of("UTC"));
        String worldFirst = HtmlExportRenderer.renderSinglePlayer(
                sampleReport(1, 1, true), now, ZoneId.of("UTC"));

        // F-150-94: summary card layout option, three progress tiers, alternating rows.
        assertTrue(partial.contains("class=\"summary-grid summary-grid--columns\""));
        assertTrue(partial.contains("class=\"progress-track\""));
        assertTrue(partial.contains("class=\"progress-fill progress-fill--partial\""));
        assertTrue(complete.contains("class=\"progress-fill progress-fill--complete\""));
        assertTrue(worldFirst.contains("class=\"progress-fill progress-fill--world-first\""));
        assertTrue(partial.contains("tbody tr:nth-child(even)"));
        // Historical class names remain present.
        assertTrue(partial.contains("class=\"summary-grid"));
        assertTrue(partial.contains("class=\"progress-fill"));
        assertTrue(worldFirst.contains("class=\"wf\""));

        // F-150-95: one print block and one page rule, added after the historic dark-mode rule.
        assertEquals(1, countOccurrences(partial, "@media print"));
        assertEquals(1, countOccurrences(partial, "@page"));
        assertTrue(partial.contains("@media (prefers-color-scheme: dark)"));
        assertTrue(partial.contains("page-break-inside"));
        assertTrue(partial.contains("display: table-header-group"));

        // Standalone / no-JS / no-URL contract is unchanged.
        assertTrue(partial.startsWith("<!DOCTYPE html>"));
        assertTrue(partial.contains("<style>"));
        assertFalse(partial.toLowerCase().contains("<script"));
        assertFalse(partial.contains("http://"));
        assertFalse(partial.contains("https://"));
        assertFalse(partial.contains("url("));
    }

    @Test
    void rendersLocalizedLabelsAndInlineSvgProgress() {
        Map<String, String> enLabels = Map.ofEntries(
                Map.entry("html.itemmilestonelog.title", "Item Milestone Log"),
                Map.entry("html.itemmilestonelog.generated", "Generated: %s"),
                Map.entry("html.itemmilestonelog.targets", "Target Completion"),
                Map.entry("html.itemmilestonelog.records", "Recorded Milestones"),
                Map.entry("html.itemmilestonelog.completion", "Completion"),
                Map.entry("html.itemmilestonelog.world_first", "World First"),
                Map.entry("html.itemmilestonelog.lang", "en"));
        Map<String, String> jaLabels = Map.ofEntries(
                Map.entry("html.itemmilestonelog.title", "アイテムマイルストーンログ"),
                Map.entry("html.itemmilestonelog.generated", "生成日時: %s"),
                Map.entry("html.itemmilestonelog.targets", "目標達成率"),
                Map.entry("html.itemmilestonelog.records", "記録済みマイルストーン"),
                Map.entry("html.itemmilestonelog.completion", "達成率"),
                Map.entry("html.itemmilestonelog.world_first", "世界初"),
                Map.entry("html.itemmilestonelog.lang", "ja"));
        HtmlExportRenderer.LabelProvider en = (key, args) -> {
            String template = enLabels.getOrDefault(key, key);
            return args.length == 0 ? template : String.format(Locale.ROOT, template, args);
        };
        HtmlExportRenderer.LabelProvider ja = (key, args) -> {
            String template = jaLabels.getOrDefault(key, key);
            return args.length == 0 ? template : String.format(Locale.ROOT, template, args);
        };
        Instant now = Instant.parse("2026-11-24T12:34:56Z");
        ZoneId zone = ZoneId.of("UTC");
        HtmlExportRenderer.PlayerReport report = sampleReport(1, 1, true);

        assertEquals("en", HtmlExportRenderer.languageTag("en_us"));
        assertEquals("ja", HtmlExportRenderer.languageTag("ja_jp"));

        String enHtml = HtmlExportRenderer.renderSinglePlayer(
                report, now, zone, ExportOptions.DEFAULT, "en", en, false);
        assertTrue(enHtml.contains("<html lang=\"en\">"));
        assertTrue(enHtml.contains("Generated: 2026-11-24 12:34:56 UTC"));
        assertTrue(enHtml.contains("Target Completion"));
        assertTrue(enHtml.contains("&#9733; World First"));

        String jaHtml = HtmlExportRenderer.renderSinglePlayer(
                report, now, zone, ExportOptions.DEFAULT, "ja", ja, false);
        assertTrue(jaHtml.contains("<html lang=\"ja\">"));
        assertTrue(jaHtml.contains("生成日時: 2026-11-24 12:34:56 UTC"));
        assertTrue(jaHtml.contains("目標達成率"));
        assertTrue(jaHtml.contains("世界初"));
        assertFalse(jaHtml.contains("Target Completion"));

        String svgAll = HtmlExportRenderer.renderAllPlayers(
                List.of(report), now, zone, ExportOptions.DEFAULT, "ja", ja, true);
        assertTrue(svgAll.contains("<svg"));
        assertTrue(svgAll.contains("<rect"));
        assertTrue(svgAll.contains("progress-svg-fill--world-first"));
        assertTrue(svgAll.contains("aria-label=\"達成率\""));
        assertFalse(svgAll.contains("class=\"progress-track\""));
        assertFalse(svgAll.contains("http://"));
        assertFalse(svgAll.contains("https://"));
        assertFalse(svgAll.contains("url("));
        assertFalse(svgAll.toLowerCase().contains("<script"));

        // Selection is opt-in: the shared formatVariant also enables it; CSS stays the default.
        String viaVariant = HtmlExportRenderer.renderSinglePlayer(
                report, now, zone, new ExportOptions(0, false, false, "svg"), "en", en, false);
        assertTrue(viaVariant.contains("<svg"));
        assertFalse(viaVariant.contains("class=\"progress-track\""));
    }

}
