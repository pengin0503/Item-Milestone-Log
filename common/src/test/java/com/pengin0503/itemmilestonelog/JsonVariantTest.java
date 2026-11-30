package com.pengin0503.itemmilestonelog;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PR-4 F-150-100: minify/jsonl/gzip variants keep the shipped pretty path unchanged. */
class JsonVariantTest {
    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson MINIFY = new GsonBuilder().create();

    private static JsonObject root(int format) {
        JsonObject root = new JsonObject();
        root.addProperty("format", format);
        root.addProperty("player", "A|B");
        return root;
    }

    @Test
    void prettyRemainsTheShippedGsonShape() {
        assertEquals(PRETTY.toJson(root(1)), JsonExportVariant.render(root(1), "pretty", PRETTY, MINIFY));
        assertFalse(JsonExportVariant.render(root(1), "minify", PRETTY, MINIFY).contains("\n"));
        assertTrue(JsonExportVariant.isSupported("gzip"));
        assertFalse(JsonExportVariant.isSupported("tsv"));
    }

    @Test
    void jsonlRoundTripsOneJsonObjectPerLine() {
        String lines = JsonExportVariant.renderJsonLines(List.of(root(1), root(1)), MINIFY);
        assertEquals(2, lines.split("\n", -1).length - 1);
        assertEquals(2, JsonExportVariant.parseJsonLines(lines).size());
        assertEquals("A|B", JsonExportVariant.parseJsonLines(lines).get(0).get("player").getAsString());
        assertThrows(IllegalArgumentException.class, () -> JsonExportVariant.parseJsonLines("[1,2]\n"));
    }

    @Test
    void gzipMagicSniffingAndDecodeBothWork() throws IOException {
        String text = JsonExportVariant.render(root(1), "pretty", PRETTY, MINIFY);
        byte[] gz = JsonExportVariant.gzip(text);
        assertTrue(JsonExportVariant.hasGzipMagic(gz));
        assertEquals(text, JsonExportVariant.decode(gz));
        assertFalse(JsonExportVariant.hasGzipMagic(text.getBytes(StandardCharsets.UTF_8)));
        assertEquals(text, JsonExportVariant.decode(text.getBytes(StandardCharsets.UTF_8)));
    }
}
