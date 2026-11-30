package com.pengin0503.itemmilestonelog;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure, Minecraft-free JSON variant helpers for step 7 PR-4 (F-150-100 / D-150-269, D-150-290).
 *
 * <p>{@code pretty} is the unchanged shipped Gson shape. {@code minify} uses a second, non-pretty
 * Gson supplied by the caller; {@code jsonl} writes one compact JSON object per LF-terminated line;
 * {@code gzip} wraps the rendered text with a JDK GZIP stream and a {@code .gz} file extension.
 * Nothing here performs file I/O or touches the import command: the shipped {@code .json}-only
 * import contract stays in force. Java 17 syntax only.
 */
public final class JsonExportVariant {
    public static final String PRETTY = "pretty";
    public static final String MINIFY = "minify";
    public static final String JSONL = "jsonl";
    public static final String GZIP = "gzip";

    private JsonExportVariant() {
    }

    /** All CLI variants; note {@code tsv} belongs to the CSV renderer, not to JSON. */
    public static boolean isSupported(String variant) {
        return PRETTY.equals(variant) || MINIFY.equals(variant)
                || JSONL.equals(variant) || GZIP.equals(variant);
    }

    /** Renders text for a JSON variant; gzip bytes are produced separately by {@link #gzip(String)}. */
    public static String render(JsonElement root, String variant, Gson pretty, Gson minify) {
        if (MINIFY.equals(variant)) {
            return minify.toJson(root);
        }
        if (JSONL.equals(variant)) {
            return renderJsonLines(List.of(root), minify);
        }
        return pretty.toJson(root);
    }

    /** One compact JSON object per line, LF terminated, with no header. */
    public static String renderJsonLines(Iterable<? extends JsonElement> elements, Gson minify) {
        StringBuilder sb = new StringBuilder();
        for (JsonElement element : elements) {
            if (element != null) {
                sb.append(minify.toJson(element)).append('\n');
            }
        }
        return sb.toString();
    }

    /** Reader helper: one strict JSON object per line; invalid lines fail the whole document. */
    public static List<JsonObject> parseJsonLines(String text) {
        List<JsonObject> objects = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return objects;
        }
        for (String raw : text.split("\\R", -1)) {
            if (raw.isBlank()) {
                continue;
            }
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                throw new IllegalArgumentException("invalid_format");
            }
            objects.add(parsed.getAsJsonObject());
        }
        return objects;
    }

    /** GZIP magic bytes (0x1f 0x8b), checked before choosing the decoder. */
    public static boolean hasGzipMagic(byte[] bytes) {
        return bytes != null && bytes.length >= 2
                && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B;
    }

    public static byte[] gzip(String text) throws IOException {
        byte[] source = (text != null ? text : "").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(source.length);
        try (GZIPOutputStream stream = new GZIPOutputStream(bytes)) {
            stream.write(source);
        }
        return bytes.toByteArray();
    }

    /** Decodes either GZIP bytes or plain UTF-8 bytes, selected by magic-byte sniffing. */
    public static String decode(byte[] bytes) throws IOException {
        if (hasGzipMagic(bytes)) {
            try (GZIPInputStream stream = new GZIPInputStream(new ByteArrayInputStream(bytes));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                stream.transferTo(out);
                return out.toString(StandardCharsets.UTF_8);
            }
        }
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }
}
