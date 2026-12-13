package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 授权范围（writeScopes）解析不得复用 20 万格操作量预算；真正动作/读取预算保持不变。
 * 10049×30 = 301470 格 > 200000，旧实现会把“完整表授权 + 单格写入”误拒。
 */
public class ScopeBudgetSeparationTest extends TestCase {
    private static final int BIG_ROWS = 10049;
    private static final int BIG_COLS = 30;
    private static final String BIG_SCOPE = "A1:AD10049";

    private ObjectNode snapshot() {
        ObjectNode sheet = obj().put("id", "s").put("name", "Big").put("rowCount", BIG_ROWS).put("columnCount", BIG_COLS);
        ObjectNode cellData = obj();
        ObjectNode row0 = obj().set("0", obj().put("v", "Name").put("t", 1));
        row0.set("1", obj().put("v", "Amount").put("t", 1));
        ObjectNode row1 = obj().set("0", obj().put("v", "Alice").put("t", 1));
        row1.set("1", obj().put("v", 10).put("t", 1));
        cellData.set("0", row0);
        cellData.set("1", row1);
        sheet.set("cellData", cellData);
        ObjectNode sheets = obj(); sheets.set("s", sheet);
        ObjectNode snapshot = obj().put("id", "wb");
        snapshot.set("sheetOrder", arr().add("s"));
        snapshot.set("sheets", sheets);
        return snapshot;
    }

    private ObjectNode workbookSnapshot() {
        ObjectNode snapshot = snapshot();
        ObjectNode small = obj().put("id", "t").put("name", "Small").put("rowCount", 10).put("columnCount", 10);
        small.set("cellData", obj());
        ((ObjectNode) snapshot.path("sheets")).set("t", small);
        ((ArrayNode) snapshot.path("sheetOrder")).add("t");
        return snapshot;
    }

    private ObjectNode formulaSnapshot() {
        ObjectNode snapshot = snapshot();
        ObjectNode row = obj();
        row.set("0", obj().put("v", 2).put("t", 2));
        row.set("1", obj().put("v", 3).put("t", 2));
        ((ObjectNode) snapshot.path("sheets").path("s").path("cellData")).set("0", row);
        return snapshot;
    }

    private ArrayNode scope(String range) {
        return arr().add(obj().put("sheetId", "s").put("range", range));
    }

    private ObjectNode setCell(String sheet, String range, int value) {
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setCell");
        action.set("target", obj().put("sheetId", sheet).put("range", range));
        action.put("value", value);
        return action;
    }

    private ObjectNode bigSetValues() {
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setValues");
        action.set("target", obj().put("sheetId", "s").put("range", "A100:A1100"));
        ArrayNode values = arr();
        for (int i = 0; i < 1001; i++) values.add(arr().add(i));
        action.set("values", values);
        return action;
    }

    private void reject(String expected, Runnable body) {
        try {
            body.run();
            fail("expected " + expected);
        } catch (IllegalArgumentException error) {
            assertTrue(error.getMessage(), error.getMessage().contains(expected));
        }
    }

    public void testBigScopeAllowsSingleCellButActionBudgetStillApplies() {
        ObjectNode manifest = WriteManifest.create(snapshot(), arr().add(setCell("s", "H11", 11)),
            scope(BIG_SCOPE), "s", "empty-only", false);
        assertNotNull(manifest);
        assertEquals(1, manifest.path("cells").size());

        reject("WRITE_BUDGET_EXCEEDED",
            () -> WriteManifest.create(snapshot(), arr().add(bigSetValues()), scope(BIG_SCOPE), "s", "empty-only", false));
    }

    public void testTenColumnBigScopeStillPasses() {
        ObjectNode manifest = WriteManifest.create(snapshot(), arr().add(setCell("s", "H11", 11)),
            scope("A1:J10049"), "s", "empty-only", false);
        assertEquals(1, manifest.path("cells").size());
    }

    public void testWorkbookScopeWithUnrelatedBigSheetAllowsSmallWrite() {
        ArrayNode scopes = arr().add(obj().put("sheetId", "s").put("range", BIG_SCOPE))
            .add(obj().put("sheetId", "t").put("range", "A1:J10"));
        ObjectNode manifest = WriteManifest.create(workbookSnapshot(), arr().add(setCell("t", "A1", 7)),
            scopes, "t", "empty-only", false, "workbook");
        assertEquals(1, manifest.path("cells").size());
    }

    public void testB5FormatBigScopeSingleCellPasses() {
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setStyle");
        action.set("target", obj().put("sheetId", "s").put("range", "H11"));
        action.put("background", "#112233");
        ObjectNode manifest = WriteManifest.previewB5Format(snapshot(), action, scope(BIG_SCOPE));
        assertNotNull(manifest.path("patch"));
    }

    public void testMergeFormulaFilterBigScopeSmallTargetsPass() {
        ObjectNode merge = obj().put("schemaVersion", "2.0").put("type", "merge");
        merge.set("target", obj().put("sheetId", "s").put("range", "C1:D2"));
        assertNotNull(MergeManifest.preview(snapshot(), merge, scope(BIG_SCOPE)));

        ObjectNode formula = obj().put("schemaVersion", "2.0").put("type", "setFormula");
        formula.set("target", obj().put("sheetId", "s").put("range", "C1"));
        formula.put("formula", "=A1+B1");
        assertNotNull(FormulaManifest.preview(formulaSnapshot(), formula, scope(BIG_SCOPE)));

        ObjectNode filter = obj().put("schemaVersion", "2.0").put("type", "setFilter");
        filter.set("target", obj().put("sheetId", "s").put("range", "A1:A4"));
        filter.put("columnIndex", 0);
        filter.set("filters", arr().add("Alice"));
        assertNotNull(FilterManifest.preview(snapshot(), filter, scope(BIG_SCOPE)));
    }

    public void testActionOutsideScopeAndScopeSheetBoundaryStillReject() {
        reject("WRITE_SCOPE_DENIED", () -> WriteManifest.create(snapshot(), arr().add(setCell("s", "H11", 11)),
            scope("A1:J10"), "s", "empty-only", false));
        reject("WRITE_SCOPE_INVALID", () -> WriteManifest.checkScopes(scope("A1:AD10050"), snapshot()));
    }

    public void testReadAndActionRangeBudgetRemainsTwoHundredThousand() {
        reject("20万", () -> AgentTools.range("A1:AD10049"));
        int[] scope = AgentTools.scopeRange("A1:AD10049");
        assertEquals(0, scope[0]);
        assertEquals(10048, scope[2]);
        assertEquals(29, scope[3]);
    }
}
