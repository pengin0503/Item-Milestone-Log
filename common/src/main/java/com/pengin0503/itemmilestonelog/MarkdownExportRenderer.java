package com.pengin0503.itemmilestonelog;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java Markdown export renderer (step 7 PR-4, F-150-97 / D-150-266).
 *
 * <p>Consumes the same {@link HtmlExportRenderer.PlayerReport} shape as the HTML renderer, so every
 * format reads the one shared snapshot and the one shared {@link ExportOptions} in the same order.
 * Headings, tables and bullet lists only; no dependency on Minecraft, the client, or the network.
 * Java 17 syntax only (1.20.1-forge compiles {@code common/} with a Java 17 toolchain).
 */
public final class MarkdownExportRenderer {
    public static final String ALL_PLAYERS_MD_FILE = HtmlExportRenderer.ALL_PLAYERS_BASE_NAME + ".md";

    private MarkdownExportRenderer() {
    }

    /** Escapes one Markdown table cell: backslash, pipe, backtick and CR/LF never break a row. */
    public static String escapeField(String value) {
        return TextEscaping.escapeMarkdownTableField(value);
    }

    /** Historic-style call; the options/labels default to the plain English shape. */
    public static String render(HtmlExportRenderer.PlayerReport report, Instant generatedAt, ZoneId zone) {
        return render(report, generatedAt, zone, ExportOptions.DEFAULT, HtmlExportRenderer.DEFAULT_LABEL_PROVIDER);
    }

    /** Renders one player's Markdown report. */
    public static String render(HtmlExportRenderer.PlayerReport report, Instant generatedAt, ZoneId zone,
                                ExportOptions options, HtmlExportRenderer.LabelProvider labels) {
        HtmlExportRenderer.PlayerReport safe = report != null
                ? report
                : new HtmlExportRenderer.PlayerReport(null, "player",
                        new HtmlExportRenderer.CompletionSummary(0, 0, 0), List.of());
        StringBuilder sb = new StringBuilder(1024);
        sb.append("# ").append(escapeField(label(labels, HtmlExportRenderer.KEY_TITLE, "Item Milestone Log")))
                .append(" \u2014 ").append(escapeField(safe.playerName())).append("\n\n");
        appendMeta(sb, generatedAt, zone, options, labels);
        sb.append("## ").append(escapeField(safe.playerName())).append("\n\n");
        appendSummary(sb, safe.completion(), countWorldFirsts(safe), labels);
        appendRecords(sb, safe.rows(), labels);
        return sb.toString();
    }

    /** Historic-style all-players call. */
    public static String renderAll(List<HtmlExportRenderer.PlayerReport> reports,
                                   Instant generatedAt, ZoneId zone) {
        return renderAll(reports, generatedAt, zone,
                ExportOptions.DEFAULT, HtmlExportRenderer.DEFAULT_LABEL_PROVIDER);
    }

    /** Renders all players in one Markdown document (one section per player). */
    public static String renderAll(List<HtmlExportRenderer.PlayerReport> reports,
                                   Instant generatedAt, ZoneId zone,
                                   ExportOptions options, HtmlExportRenderer.LabelProvider labels) {
        List<HtmlExportRenderer.PlayerReport> safe = reports != null ? List.copyOf(reports) : List.of();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("# ").append(escapeField(label(labels, HtmlExportRenderer.KEY_TITLE, "Item Milestone Log")))
                .append(" \u2014 All Players\n\n");
        appendMeta(sb, generatedAt, zone, options, labels);
        if (safe.isEmpty()) {
            sb.append("_No player milestone data recorded yet._\n");
            return sb.toString();
        }
        for (HtmlExportRenderer.PlayerReport report : safe) {
            if (report == null) {
                continue;
            }
            sb.append("## ").append(escapeField(report.playerName()))
                    .append(" (").append(escapeField(String.valueOf(report.uuid()))).append(")\n\n");
            appendSummary(sb, report.completion(), countWorldFirsts(report), labels);
            appendRecords(sb, report.rows(), labels);
        }
        return sb.toString();
    }

    private static void appendMeta(StringBuilder sb, Instant generatedAt, ZoneId zone,
                                   ExportOptions options, HtmlExportRenderer.LabelProvider labels) {
        sb.append(label(labels, HtmlExportRenderer.KEY_GENERATED, "Generated: %s",
                HtmlExportRenderer.formatGeneratedAt(generatedAt, zone))).append("\n\n");
        ExportOptions safeOptions = options != null ? options : ExportOptions.DEFAULT;
        sb.append("## Options\n\n");
        sb.append("- Since days: ").append(safeOptions.sinceDays()).append('\n');
        sb.append("- Anonymized: ").append(safeOptions.anonymized()).append('\n');
        sb.append("- Snapshot: ").append(safeOptions.snapshot()).append("\n\n");
    }

    private static void appendSummary(StringBuilder sb, HtmlExportRenderer.CompletionSummary completion,
                                      int worldFirsts, HtmlExportRenderer.LabelProvider labels) {
        HtmlExportRenderer.CompletionSummary safe = completion != null
                ? completion
                : new HtmlExportRenderer.CompletionSummary(0, 0, 0);
        sb.append("- ").append(escapeField(label(labels, HtmlExportRenderer.KEY_TARGETS, "Target Completion")))
                .append(": ").append(escapeField(safe.formatSummary())).append('\n');
        sb.append("- ").append(escapeField(label(labels, HtmlExportRenderer.KEY_RECORDS, "Recorded Milestones")))
                .append(": ").append(safe.totalRecords()).append('\n');
        sb.append("- ").append(escapeField(label(labels, HtmlExportRenderer.KEY_WORLD_FIRST, "World First")))
                .append(": ").append(worldFirsts).append("\n\n");
    }

    private static void appendRecords(StringBuilder sb, List<HtmlExportRenderer.RecordRow> rows,
                                      HtmlExportRenderer.LabelProvider labels) {
        List<HtmlExportRenderer.RecordRow> safeRows = rows != null ? rows : List.of();
        if (safeRows.isEmpty()) {
            sb.append("_No milestones recorded yet._\n\n");
            return;
        }
        String item = label(labels, "markdown.itemmilestonelog.item", "Item");
        String itemId = label(labels, "markdown.itemmilestonelog.item_id", "Item ID");
        String qty = label(labels, "markdown.itemmilestonelog.qty", "Qty");
        String playtime = label(labels, "markdown.itemmilestonelog.playtime", "Playtime");
        String day = label(labels, "markdown.itemmilestonelog.day", "Day");
        String date = label(labels, "markdown.itemmilestonelog.date", "Date");
        String worldFirst = label(labels, HtmlExportRenderer.KEY_WORLD_FIRST, "World First");
        sb.append("| ").append(escapeField(item)).append(" | ").append(escapeField(itemId))
                .append(" | ").append(escapeField(qty)).append(" | ").append(escapeField(playtime))
                .append(" | ").append(escapeField(day)).append(" | ").append(escapeField(date))
                .append(" | ").append(escapeField(worldFirst)).append(" |\n");
        sb.append("| --- | --- | ---: | --- | --- | --- | --- |\n");
        for (HtmlExportRenderer.RecordRow row : safeRows) {
            String name = row.itemName().isBlank() || row.itemName().equals(row.itemId())
                    ? "\u2014" : row.itemName();
            sb.append("| ").append(escapeField(name)).append(" | ").append(escapeField(row.itemId()))
                    .append(" | ").append(row.count()).append(" | ").append(escapeField(row.playtime()))
                    .append(" | ").append(escapeField(row.dayText().isEmpty() ? "\u2014" : row.dayText()))
                    .append(" | ").append(escapeField(row.dateText().isEmpty() ? "\u2014" : row.dateText()))
                    .append(" | ").append(row.worldFirst() ? escapeField(worldFirst) : "").append(" |\n");
        }
        sb.append('\n');
    }

    private static int countWorldFirsts(HtmlExportRenderer.PlayerReport report) {
        int count = 0;
        for (HtmlExportRenderer.RecordRow row : report.rows()) {
            if (row.worldFirst()) {
                count++;
            }
        }
        return count;
    }

    /** Resolves a shared HTML lang key (or a Markdown-only fallback) with optional %s arguments. */
    private static String label(HtmlExportRenderer.LabelProvider labels, String key, String fallback,
                                Object... args) {
        String value = null;
        if (labels != null) {
            try {
                value = labels.label(key, args);
            } catch (RuntimeException ignored) {
                value = null;
            }
        }
        if (value == null || value.isBlank() || key.equals(value)) {
            value = fallback;
        }
        return args == null || args.length == 0 ? value : String.format(Locale.ROOT, value, args);
    }
}
