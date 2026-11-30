package com.pengin0503.itemmilestonelog;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure CSV target-import parser for step 7 PR-4 (F-150-101 / D-150-271).
 *
 * <p>Only the target ID and count columns are read; record, world-first and analysis columns are
 * ignored. The line cap is the same {@link ClientExportLogic#MAX_LINES} constant used by the client
 * exporter. No Minecraft types, no file I/O and no SavedData access: the command layer resolves the
 * IDs through the existing {@code add} route and writes nothing else. Java 17 syntax only.
 */
public final class CsvTargetImport {
    public static final int MAX_LINES = ClientExportLogic.MAX_LINES;

    /** One accepted target row, with its 1-based physical line number for error messages. */
    public record TargetLine(String itemId, int count, int lineNumber) {
    }

    /** Parse result; {@code limitExceeded} is true when rows beyond {@link #MAX_LINES} were present. */
    public record Result(List<TargetLine> targets, int skipped, boolean limitExceeded) {
        public Result {
            targets = List.copyOf(targets);
        }
    }

    private CsvTargetImport() {
    }

    /**
     * Parses a CSV document. A header containing {@code item_id}/{@code count} selects those column
     * indexes; otherwise the shipped server CSV layout (columns 2 and 3) is used, falling back to a
     * two-column {@code item_id,count} file for short rows.
     */
    public static Result parse(String content, char delimiter) {
        List<TargetLine> targets = new ArrayList<>();
        int skipped = 0;
        boolean limitExceeded = false;
        if (content == null || content.isEmpty()) {
            return new Result(targets, skipped, limitExceeded);
        }
        String[] lines = content.split("\\R", -1);
        int idIndex = 2;
        int countIndex = 3;
        int start = 0;
        String header = lines[0];
        if (!header.isEmpty() && header.charAt(0) == CsvExportRenderer.UTF8_BOM) {
            header = header.substring(1);
        }
        List<String> headerCells = parseLine(header, delimiter);
        int foundId = indexOfIgnoreCase(headerCells, "item_id");
        int foundCount = indexOfIgnoreCase(headerCells, "count");
        if (foundId >= 0 && foundCount >= 0) {
            idIndex = foundId;
            countIndex = foundCount;
            start = 1;
        } else if (headerCells.size() < 4) {
            idIndex = 0;
            countIndex = 1;
            start = 0;
        }
        int rows = 0;
        for (int i = start; i < lines.length; i++) {
            String line = lines[i];
            if (line == null || line.isBlank()) {
                continue;
            }
            if (i == 0 && !line.isEmpty() && line.charAt(0) == CsvExportRenderer.UTF8_BOM) {
                line = line.substring(1);
            }
            if (rows >= MAX_LINES) {
                limitExceeded = true;
                break;
            }
            rows++;
            List<String> cells = parseLine(line, delimiter);
            String id = cells.size() > idIndex ? cells.get(idIndex).trim() : "";
            String rawCount = cells.size() > countIndex ? cells.get(countIndex).trim() : "";
            int count;
            try {
                count = Integer.parseInt(rawCount);
            } catch (NumberFormatException e) {
                skipped++;
                continue;
            }
            if (id.isEmpty() || count < 1) {
                skipped++;
                continue;
            }
            targets.add(new TargetLine(id, count, i + 1));
        }
        return new Result(targets, skipped, limitExceeded);
    }

    /** Minimal RFC 4180 field splitter: quotes, doubled quotes and embedded delimiters. */
    public static List<String> parseLine(String line, char delimiter) {
        List<String> cells = new ArrayList<>();
        if (line == null) {
            return cells;
        }
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"' && cell.length() == 0) {
                quoted = true;
            } else if (c == delimiter) {
                cells.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        cells.add(cell.toString());
        return cells;
    }

    private static int indexOfIgnoreCase(List<String> cells, String wanted) {
        for (int i = 0; i < cells.size(); i++) {
            if (wanted.equalsIgnoreCase(cells.get(i).trim())) {
                return i;
            }
        }
        return -1;
    }
}
