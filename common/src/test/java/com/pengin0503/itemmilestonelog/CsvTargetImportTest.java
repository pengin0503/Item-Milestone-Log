package com.pengin0503.itemmilestonelog;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PR-4 F-150-101: CSV target import reads ID/count only and caps at MAX_LINES. */
class CsvTargetImportTest {
    @Test
    void readsOnlyTargetColumnsAndIgnoresRecordColumns() {
        String content = "\uFEFF" + CsvExportRenderer.HEADER_LINE + "\r\n"
                + "uuid,Alice,minecraft:diamond,64,\"Diamond\",72000,\"1h\",1,100,2026-11-24,false,now,UTC,\r\n"
                + "uuid,Bob,minecraft:iron_ingot,1,,,0,,,,false,,,\r\n";
        CsvTargetImport.Result result = CsvTargetImport.parse(content, ',');
        assertEquals(2, result.targets().size());
        assertEquals("minecraft:diamond", result.targets().get(0).itemId());
        assertEquals(64, result.targets().get(0).count());
        assertEquals(2, result.targets().get(0).lineNumber());
        assertEquals("minecraft:iron_ingot", result.targets().get(1).itemId());
        assertEquals(0, result.skipped());
        assertFalse(result.limitExceeded());
    }

    @Test
    void twoColumnFileAndQuotedFieldsAreAccepted() {
        String content = "item_id,count\n\"minecraft:oak,log\",5\nbad,not-a-number\n";
        CsvTargetImport.Result result = CsvTargetImport.parse(content, ',');
        assertEquals(1, result.targets().size());
        assertEquals("minecraft:oak,log", result.targets().get(0).itemId());
        assertEquals(5, result.targets().get(0).count());
        assertEquals(1, result.skipped());
    }

    @Test
    void tsvRowsAreDelimitedAndLineCapped() {
        StringBuilder sb = new StringBuilder("item_id\tcount\n");
        for (int i = 0; i < CsvTargetImport.MAX_LINES + 10; i++) {
            sb.append("minecraft:diamond\t1\n");
        }
        CsvTargetImport.Result result = CsvTargetImport.parse(sb.toString(), '\t');
        assertEquals(CsvTargetImport.MAX_LINES, result.targets().size());
        assertTrue(result.limitExceeded());
    }
}
