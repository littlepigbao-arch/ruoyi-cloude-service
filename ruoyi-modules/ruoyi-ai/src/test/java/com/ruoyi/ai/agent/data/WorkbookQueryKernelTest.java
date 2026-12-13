package com.ruoyi.ai.agent.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.ruoyi.ai.agent.AgentJson;
import com.ruoyi.ai.agent.WriteManifest;
import junit.framework.TestCase;

import java.util.*;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 1 只读查询内核的离线验收（Q01-Q06 中可离线验证的部分）。
 *
 * 全部使用真实实现类与内存 snapshot 夹具：不 mock 被测逻辑、不连数据库、不连模型。
 */
public class WorkbookQueryKernelTest extends TestCase {
    private static final String TARGET_A = "225A2330-010-001";
    private static final String TARGET_B = "225A2330-010-501";

    public void testDistinctExcludesHeaderAndBlankButPreservesZeroAndTypedValues() {
        ObjectNode snapshot = book();
        ObjectNode sheet = sheet("s", "SSPL(CPC)", 6000, 5);
        addSheet(snapshot, sheet);
        ObjectNode cells = sheet.with("cellData");
        text(cells, 0, 3, "不属于正文");
        text(cells, 1, 3, "零组件名称");
        text(cells, 2, 3, " ");
        ObjectNode args = obj().put("sheetId", "s").put("columnName", "零组件名称").put("headerRow", 2);
        assertEquals(0, WorkbookQueryService.countDistinct(snapshot, args, new WorkbookQueryService.Budget()));
        number(cells, 3, 3, 0);
        cells.putObject("4").putObject("3").put("v", 0.0).put("t", 2);
        text(cells, 5, 3, "0");
        text(cells, 5001, 3, "零组件名称");
        assertEquals(3, WorkbookQueryService.countDistinct(snapshot, args, new WorkbookQueryService.Budget()));
    }

    public void testDistinctRefusesPartialAndAmbiguousSources() {
        ObjectNode snapshot = book();
        ObjectNode sheet = sheet("s", "SSPL(CPC)", 50, 5);
        addSheet(snapshot, sheet);
        ObjectNode cells = sheet.with("cellData");
        text(cells, 0, 3, "零组件名称");
        text(cells, 1, 3, "甲");
        ObjectNode args = obj().put("sheetId", "s").put("columnName", "零组件名称");
        expectDistinctFailure(() -> WorkbookQueryService.countDistinct(snapshot, args,
            new WorkbookQueryService.Budget(1, 3000)), "QUERY_BUDGET_EXCEEDED");
        snapshot.put("snapshotTruncated", true);
        expectDistinctFailure(() -> WorkbookQueryService.countDistinct(snapshot, args,
            new WorkbookQueryService.Budget()), "SOURCE_TRUNCATED");
        snapshot.remove("snapshotTruncated");
        cells.putObject("2").putObject("3").put("f", "=D2");
        expectDistinctFailure(() -> WorkbookQueryService.countDistinct(snapshot, args,
            new WorkbookQueryService.Budget()), "SOURCE_UNREADABLE");
        text(cells, 0, 1, "零组件名称");
        expectDistinctFailure(() -> WorkbookQueryService.validateDistinctSource(snapshot, args), "QUERY_COLUMN_AMBIGUOUS");
    }

    private static void expectDistinctFailure(Runnable action, String code) {
        try {
            action.run();
            fail("Expected " + code);
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith(code + ":"));
        }
    }

    // ---------------------------------------------------------------- fixtures

    private static void text(ObjectNode cellData, int row, int col, String value) {
        ObjectNode line = cellData.has(String.valueOf(row)) && cellData.path(String.valueOf(row)).isObject()
            ? (ObjectNode) cellData.path(String.valueOf(row)) : obj();
        line.set(String.valueOf(col), obj().put("v", value).put("t", 1));
        cellData.set(String.valueOf(row), line);
    }

    private static void number(ObjectNode cellData, int row, int col, int value) {
        ObjectNode line = cellData.has(String.valueOf(row)) && cellData.path(String.valueOf(row)).isObject()
            ? (ObjectNode) cellData.path(String.valueOf(row)) : obj();
        line.set(String.valueOf(col), obj().put("v", value).put("t", 2));
        cellData.set(String.valueOf(row), line);
    }

    private static ObjectNode sheet(String id, String name, int rowCount, int columnCount) {
        ObjectNode sheet = obj().put("id", id).put("name", name).put("rowCount", rowCount).put("columnCount", columnCount);
        sheet.set("cellData", obj());
        return sheet;
    }

    private static ObjectNode book() {
        ObjectNode out = obj().put("id", "wb");
        out.set("sheets", obj());
        out.set("sheetOrder", arr());
        return out;
    }

    private static void addSheet(ObjectNode book, ObjectNode sheet) {
        ((ObjectNode) book.path("sheets")).set(sheet.path("id").asText(), sheet);
        ((ArrayNode) book.path("sheetOrder")).add(sheet.path("id").asText());
    }

    private static ObjectNode emptyWhere(String whereJson) {
        return (ObjectNode) parse("{\"where\":" + whereJson + "}");
    }

    private ObjectNode query(ObjectNode snapshot, JsonNode spec) {
        return WorkbookQueryService.execute(snapshot, "rev-1", spec, new WorkbookQueryService.Budget());
    }

    private static List<String> addresses(JsonNode result) {
        List<String> addresses = new ArrayList<>();
        for (JsonNode hit : result.path("hits")) {
            addresses.add(hit.path("address").asText());
        }
        return addresses;
    }

    private static List<Long> rows(JsonNode result) {
        List<Long> rows = new ArrayList<>();
        for (JsonNode hit : result.path("hits")) {
            rows.add(hit.path("row").asLong());
        }
        return rows;
    }

    /** 10049 行 × 3 列；目标编号只在 1-based 第 5002 行与第 10049 行（末行）出现。声明容量故意为 20000 行。 */
    private ObjectNode bigFixture() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s1", "SSPL(IDEAL)", 20000, 5);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "ID");
        text(cells, 0, 1, "零组件编号");
        text(cells, 0, 2, "数量");
        for (int row = 1; row < 10048; row++) {
            text(cells, row, 0, "P" + row);
            text(cells, row, 1, row == 5001 ? TARGET_A : "F-" + row);
            number(cells, row, 2, row);
        }
        text(cells, 10048, 0, "P-last");
        text(cells, 10048, 1, TARGET_B);
        number(cells, 10048, 2, 0);
        addSheet(book, sheet);
        return book;
    }

    // ---------------------------------------------------------------- Q01 / Q02

    public void testQ01FullScanFindsTargetsBeyondPreviewAndLastRow() {
        ObjectNode result = query(bigFixture(), emptyWhere(
            "{\"column\":{\"letter\":\"B\"},\"op\":\"in\",\"values\":[\"" + TARGET_A + "\",\"" + TARGET_B + "\"]}"));
        assertEquals("COMPLETE", result.path("status").asText());
        assertTrue(result.path("complete").asBoolean());
        assertEquals(2L, result.path("totals").path("matched").asLong());
        assertEquals(2L, result.path("totals").path("returned").asLong());
        assertEquals(Arrays.asList("B5002", "B10049"), addresses(result));
        JsonNode first = result.path("hits").get(0);
        assertEquals("s1", first.path("sheetId").asText());
        assertEquals("SSPL(IDEAL)", first.path("sheetName").asText());
        assertEquals(5002L, first.path("row").asLong());
        assertEquals(TARGET_A, first.path("matchedValue").asText());
        assertEquals(TARGET_A, first.path("values").path("B").asText());
        // 全量扫描：10049 行 × 3 列 = 30147 个单元格，声明容量 20000 行不被当作边界。
        assertEquals(30147L, result.path("totals").path("scannedCells").asLong());
        JsonNode sheetCoverage = result.path("sheets").get(0);
        assertEquals(20000L, sheetCoverage.path("declaredRows").asLong());
        assertEquals("A1:C10049", sheetCoverage.path("effectiveRange").asText());
        assertEquals("SSPL(IDEAL)", sheetCoverage.path("sheetName").asText());
        assertTrue(result.path("source").path("digest").asText().length() > 0);
        assertEquals("rev-1", result.path("source").path("revision").asText());
    }

    public void testQ02NoMatchOnlyAfterCompleteScan() {
        ObjectNode result = query(bigFixture(), emptyWhere(
            "{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"NO-SUCH-NUMBER\"]}"));
        assertEquals("COMPLETE", result.path("status").asText());
        assertTrue(result.path("complete").asBoolean());
        assertEquals(0L, result.path("totals").path("matched").asLong());
        // 无匹配结论必须建立在全量扫描之上。
        assertEquals(30147L, result.path("totals").path("scannedCells").asLong());
        assertEquals(0, result.path("hits").size());
    }

    // ---------------------------------------------------------------- Q03 exact matching

    private ObjectNode exactFixture() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "编号表", 20, 2);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "编号");
        String[] values = {"007", "7", "0012", "12", "AB-12", "ab-12", "AB12", "A-B-12", "007", " 007",
            TARGET_A, "225A2330-010-0010"};
        for (int i = 0; i < values.length; i++) {
            text(cells, i + 1, 0, values[i]);
        }
        addSheet(book, sheet);
        return book;
    }

    public void testQ03ExactMatchPreservesLeadingZerosHyphensAndCase() {
        ObjectNode fixture = exactFixture();
        assertEquals(Arrays.asList("A2", "A10"), addresses(query(fixture, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}"))));
        assertEquals(Arrays.asList("A6"), addresses(query(fixture, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"AB-12\"]}"))));
        // "12" 不得匹配 "0012" / " 007" 之类的相似值，也不得改写原值。
        assertEquals(Arrays.asList("A5"), addresses(query(fixture, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"12\"]}"))));
        assertEquals(Arrays.asList("A2", "A6", "A10"), addresses(query(fixture, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"in\",\"values\":[\"007\",\"AB-12\"]}"))));
        // 只有显式 contains 才做包含匹配；默认不裁剪空白，所以 " 007" 不被 equals "007" 命中。
        assertEquals(Arrays.asList("A12", "A13"), addresses(query(fixture, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"contains\",\"values\":[\"225A2330-010\"]}"))));
        ObjectNode insensitive = emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"ab-12\"]}");
        insensitive.put("caseSensitive", false);
        assertEquals(Arrays.asList("A6", "A7"), addresses(query(fixture, insensitive)));
        ObjectNode trimmed = emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}");
        trimmed.put("trim", true);
        assertEquals(Arrays.asList("A2", "A10", "A11"), addresses(query(fixture, trimmed)));
    }

    public void testQ03DuplicateValuesAllReturned() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "重复", 10, 2);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "编号");
        text(cells, 1, 0, "DUP");
        text(cells, 2, 0, "DUP");
        text(cells, 3, 0, "DUP");
        addSheet(book, sheet);
        ObjectNode result = query(book, emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"DUP\"]}"));
        assertEquals(3L, result.path("totals").path("matched").asLong());
        assertEquals(Arrays.asList("A2", "A3", "A4"), addresses(result));
    }

    public void testNumericOperatorsAreExplicitAndDecimal() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "数值", 10, 2);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        String[] values = {"0", "10", "20", "-5", "10.50", "abc", ""};
        for (int i = 0; i < values.length; i++) {
            text(cells, i + 1, 0, values[i]);
        }
        addSheet(book, sheet);
        // eq 为十进制数值相等：10 命中 "10"，不命中 "10.50"（后者是 10.5）。
        assertEquals(Arrays.asList("A3"), addresses(query(book, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"eq\",\"values\":[10]}"))));
        assertEquals(Arrays.asList("A4", "A6"), addresses(query(book, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"gt\",\"values\":[10]}"))));
        assertEquals(Arrays.asList("A3", "A4", "A6"), addresses(query(book, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"gte\",\"values\":[10]}"))));
        assertEquals(Arrays.asList("A2", "A5"), addresses(query(book, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"lt\",\"values\":[10]}"))));
        assertEquals(Arrays.asList("A2", "A3", "A5"), addresses(query(book, emptyWhere(
            "{\"column\":{\"letter\":\"A\"},\"op\":\"lte\",\"values\":[10]}"))));
        // 非数值与空值不匹配、也不报错。
        assertEquals(0, query(book, emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"eq\",\"values\":[999]}"))
            .path("totals").path("matched").asInt());
    }

    // ---------------------------------------------------------------- Q04 hidden / filtered

    public void testQ04HiddenAndFilteredRowsAreIncludedAndQueryIsReadOnly() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "隐藏筛选", 10, 2);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "编号");
        text(cells, 1, 0, "X");
        text(cells, 2, 0, "Y");
        text(cells, 3, 0, "X");
        text(cells, 4, 0, "X");
        sheet.set("rowData", parse("{\"3\":{\"hd\":1}}"));
        addSheet(book, sheet);
        book.set("resources", arr().add(obj().put("name", "SHEET_FILTER_PLUGIN")
            .put("data", "{\"s\":{\"ref\":{\"startRow\":0,\"endRow\":9,\"startColumn\":0,\"endColumn\":1},"
                + "\"cachedFilteredOut\":[4],\"filterColumns\":[]}}")));
        String before = WriteManifest.digest(book);
        ObjectNode result = query(book, emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"X\"]}"));
        assertEquals(Arrays.asList("A2", "A4", "A5"), addresses(result));
        assertTrue(result.path("rules").path("includeHiddenRows").asBoolean());
        assertTrue(result.path("rules").path("includeFilteredRows").asBoolean());
        assertEquals("查询不得改变工作簿状态", before, WriteManifest.digest(book));
    }

    // ---------------------------------------------------------------- Q05 cross sheet / late sheet / gaps

    private ObjectNode multiSheetFixture(int sheetCount) {
        ObjectNode book = book();
        for (int i = 0; i < sheetCount; i++) {
            ObjectNode sheet = sheet("s" + i, "Sheet" + i, 6000, 3);
            ObjectNode cells = (ObjectNode) sheet.path("cellData");
            text(cells, 0, 0, "ID");
            text(cells, 0, 1, "编号");
            text(cells, 1, 0, "P" + i);
            text(cells, 1, 1, "FILL-" + i);
            if (i == 20) {
                // 尾部空洞：第 2 行之后直接跳到第 5001 行。
                text(cells, 5000, 0, "P-late");
                text(cells, 5000, 1, TARGET_A);
            }
            addSheet(book, sheet);
        }
        ObjectNode empty = sheet("empty", "无表头", 10, 2);
        addSheet(book, empty);
        return book;
    }

    public void testQ05WorkbookScopeFindsLateSheetAndTailGap() {
        ObjectNode result = query(multiSheetFixture(24), emptyWhere(
            "{\"column\":{\"name\":\"编号\"},\"op\":\"equals\",\"values\":[\"" + TARGET_A + "\"]}"));
        assertEquals("COMPLETE", result.path("status").asText());
        assertEquals(1L, result.path("totals").path("matched").asLong());
        JsonNode hit = result.path("hits").get(0);
        assertEquals("s20", hit.path("sheetId").asText());
        assertEquals(5001L, hit.path("row").asLong());
        assertEquals("B5001", hit.path("address").asText());
        // 无表头的 Sheet 被显式记录为跳过，而不是静默当成无匹配。
        boolean skippedRecorded = false;
        for (JsonNode coverage : result.path("sheets")) {
            if ("empty".equals(coverage.path("sheetId").asText())) {
                assertFalse(coverage.path("applied").asBoolean());
                assertTrue(coverage.path("reason").asText().contains("COLUMN_NOT_FOUND"));
                skippedRecorded = true;
            }
        }
        assertTrue(skippedRecorded);
    }

    public void testQ05ExplicitSingleSheetScopeDoesNotQueryOthers() {
        ObjectNode fixture = multiSheetFixture(24);
        ObjectNode spec = emptyWhere("{\"column\":{\"name\":\"编号\"},\"op\":\"equals\",\"values\":[\"" + TARGET_A + "\"]}");
        spec.set("sheetIds", arr().add("s0"));
        ObjectNode result = query(fixture, spec);
        assertEquals("COMPLETE", result.path("status").asText());
        assertEquals(0L, result.path("totals").path("matched").asLong());
        assertEquals(1, result.path("sheets").size());
        assertEquals("s0", result.path("sheets").get(0).path("sheetId").asText());
    }

    public void testQ05ColumnCanBeSelectedByIndexOrLetter() {
        ObjectNode byLetter = query(multiSheetFixture(24), emptyWhere(
            "{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"" + TARGET_A + "\"]}"));
        ObjectNode byIndex = query(multiSheetFixture(24), emptyWhere(
            "{\"column\":{\"index\":1},\"op\":\"equals\",\"values\":[\"" + TARGET_A + "\"]}"));
        assertEquals(addresses(byLetter), addresses(byIndex));
        assertEquals(Arrays.asList("B5001"), addresses(byIndex));
    }

    public void testUnknownExplicitSheetIsIncompleteNotNoMatch() {
        ObjectNode spec = emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"x\"]}");
        spec.set("sheetIds", arr().add("no-such-sheet"));
        ObjectNode result = query(bigFixture(), spec);
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("reason").asText().contains("SOURCE_UNREADABLE"));
    }

    public void testExplicitSheetMissingNamedColumnIsRejected() {
        ObjectNode spec = emptyWhere("{\"column\":{\"name\":\"不存在的列\"},\"op\":\"equals\",\"values\":[\"x\"]}");
        spec.set("sheetIds", arr().add("s1"));
        try {
            query(bigFixture(), spec);
            fail("指定 Sheet 缺少列名时必须拒绝，而不是静默跳过");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_COLUMN_NOT_FOUND"));
        }
    }

    // ---------------------------------------------------------------- Q06 paging / budget / timeout

    private ObjectNode duplicateFixture(int count) {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "重复", count + 2, 2);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "编号");
        for (int row = 1; row <= count; row++) {
            text(cells, row, 0, "DUP");
        }
        addSheet(book, sheet);
        return book;
    }

    public void testQ06PagingIsStableWithoutGapsOrDuplicates() {
        ObjectNode fixture = duplicateFixture(45);
        ObjectNode firstSpec = emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"DUP\"]}");
        firstSpec.put("pageSize", 20);
        ObjectNode page1 = query(fixture, firstSpec);
        assertEquals("page1 matched", 45L, page1.path("totals").path("matched").asLong());
        assertEquals("page1 hits", 20, page1.path("hits").size());
        assertFalse("page1 has next cursor", page1.path("pages").path("nextCursor").isNull());
        assertEquals("page1 offset", 0L, page1.path("totals").path("offset").asLong());

        ObjectNode secondSpec = firstSpec.deepCopy();
        secondSpec.put("cursor", page1.path("pages").path("nextCursor").asText());
        ObjectNode page2 = query(fixture, secondSpec);
        assertEquals("page2 hits", 20, page2.path("hits").size());
        assertEquals("page2 offset", 20L, page2.path("totals").path("offset").asLong());

        ObjectNode thirdSpec = firstSpec.deepCopy();
        thirdSpec.put("cursor", page2.path("pages").path("nextCursor").asText());
        ObjectNode page3 = query(fixture, thirdSpec);
        assertEquals("page3 hits", 5, page3.path("hits").size());
        assertEquals("page3 offset", 40L, page3.path("totals").path("offset").asLong());
        assertTrue("page3 last page", page3.path("pages").path("nextCursor").isNull());

        List<String> all = new ArrayList<>();
        all.addAll(addresses(page1));
        all.addAll(addresses(page2));
        all.addAll(addresses(page3));
        assertEquals(45, all.size());
        assertEquals(45, new LinkedHashSet<>(all).size());
        List<String> expected = new ArrayList<>();
        for (int row = 2; row <= 46; row++) {
            expected.add("A" + row);
        }
        assertEquals(expected, all);
    }

    public void testQ06CursorIsBoundToSourceAndQuery() {
        ObjectNode fixture = duplicateFixture(45);
        ObjectNode spec = emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"DUP\"]}");
        spec.put("pageSize", 20);
        String cursor = query(fixture, spec).path("pages").path("nextCursor").asText();

        ObjectNode staleSpec = spec.deepCopy();
        staleSpec.put("cursor", cursor);
        try {
            WorkbookQueryService.execute(fixture, "rev-2", staleSpec, new WorkbookQueryService.Budget());
            fail("来源版本变化后 cursor 必须失效");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_CURSOR_STALE"));
        }

        ObjectNode changedSpec = spec.deepCopy();
        changedSpec.put("cursor", cursor);
        changedSpec.set("where", parse("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"OTHER\"]}"));
        try {
            WorkbookQueryService.execute(fixture, "rev-1", changedSpec, new WorkbookQueryService.Budget());
            fail("查询条件变化后 cursor 必须失效");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_CURSOR_INVALID"));
        }
    }

    public void testQ06CellBudgetExceededIsIncompleteNotNoMatch() {
        ObjectNode spec = emptyWhere("{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"NO-SUCH\"]}");
        ObjectNode result = WorkbookQueryService.execute(bigFixture(), "rev-1", spec,
            new WorkbookQueryService.Budget(1000, 3000));
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("reason").asText(), result.path("reason").asText().contains("QUERY_BUDGET_EXCEEDED"));
        assertTrue(result.path("pages").path("nextCursor").isNull());
        assertEquals(0, result.path("hits").size());
    }

    public void testQ06TimeoutIsIncompleteNotNoMatch() {
        ObjectNode spec = emptyWhere("{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"" + TARGET_A + "\"]}");
        ObjectNode result = WorkbookQueryService.execute(bigFixture(), "rev-1", spec,
            new WorkbookQueryService.Budget(2_000_000L, 0));
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("reason").asText(), result.path("reason").asText().contains("QUERY_TIMEOUT"));
    }

    // ---------------------------------------------------------------- bounded AND/OR

    public void testBoundedAndOrCombinations() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "组合", 10, 3);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "类别");
        text(cells, 0, 1, "数量");
        String[][] rows = {{"A", "10"}, {"A", "20"}, {"B", "10"}, {"B", "30"}};
        for (int i = 0; i < rows.length; i++) {
            text(cells, i + 1, 0, rows[i][0]);
            text(cells, i + 1, 1, rows[i][1]);
        }
        addSheet(book, sheet);

        ObjectNode andResult = query(book, emptyWhere("{\"and\":["
            + "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"A\"]},"
            + "{\"column\":{\"letter\":\"B\"},\"op\":\"gt\",\"values\":[15]}]}"));
        assertEquals(Arrays.asList(3L), rows(andResult));

        ObjectNode orResult = query(book, emptyWhere("{\"or\":["
            + "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"B\"]},"
            + "{\"column\":{\"letter\":\"B\"},\"op\":\"lt\",\"values\":[15]}]}"));
        assertEquals(Arrays.asList(2L, 4L, 5L), rows(orResult));

        ObjectNode nested = query(book, emptyWhere("{\"and\":["
            + "{\"or\":[{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"A\"]},"
            + "{\"column\":{\"letter\":\"B\"},\"op\":\"eq\",\"values\":[30]}]},"
            + "{\"column\":{\"letter\":\"B\"},\"op\":\"gte\",\"values\":[20]}]}"));
        assertEquals(Arrays.asList(3L, 5L), rows(nested));
    }

    public void testConditionBoundsAndUnknownOperatorsAreRejected() {
        assertSpecRejected("{\"and\":[{\"or\":[{\"and\":["
            + "{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"A\"]}]}]}]}");
        StringBuilder leaves = new StringBuilder("{\"and\":[");
        for (int i = 0; i < 9; i++) {
            if (i > 0) {
                leaves.append(',');
            }
            leaves.append("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"").append(i).append("\"]}");
        }
        leaves.append("]}");
        assertSpecRejected(leaves.toString());
        assertSpecRejected("{\"column\":{\"letter\":\"A\"},\"op\":\"like\",\"values\":[\"A\"]}");
        assertSpecRejected("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[]}");
        // 缺少 where。
        try {
            query(exactFixture(), obj());
            fail("缺少 where 必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_SPEC_INVALID"));
        }
        // 非契约字段。
        ObjectNode extra = emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}");
        extra.put("sql", "select * from x");
        try {
            query(exactFixture(), extra);
            fail("不得接受模型生成的 SQL/表达式字段");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("非契约参数"));
        }
    }

    private void assertSpecRejected(String whereJson) {
        try {
            query(exactFixture(), emptyWhere(whereJson));
            fail("非法查询条件必须拒绝: " + whereJson);
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_SPEC_INVALID"));
        }
    }

    public void testDuplicateHeaderNameIsAmbiguous() {
        ObjectNode book = book();
        ObjectNode sheet = sheet("s", "重名", 5, 3);
        ObjectNode cells = (ObjectNode) sheet.path("cellData");
        text(cells, 0, 0, "编号");
        text(cells, 0, 1, "编号");
        text(cells, 1, 0, "x");
        text(cells, 1, 1, "x");
        addSheet(book, sheet);
        try {
            query(book, emptyWhere("{\"column\":{\"name\":\"编号\"},\"op\":\"equals\",\"values\":[\"x\"]}"));
            fail("列名重复必须拒绝而不是随意选列");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_COLUMN_AMBIGUOUS"));
        }
    }

    public void testDefaultSourceRevisionIsContentHash() {
        ObjectNode result = WorkbookQueryService.execute(exactFixture(),
            emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}"));
        assertEquals(AgentJson.hash(exactFixture()), result.path("source").path("revision").asText());
        assertEquals(WriteManifest.digest(exactFixture()), result.path("source").path("digest").asText());
    }

    public void testSourceWithoutSheetsIsIncomplete() {
        ObjectNode result = query(obj(), emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"x\"]}"));
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertTrue(result.path("reason").asText().contains("SOURCE_UNREADABLE"));
    }

    // ---------------------------------------------------------------- snapshot truncation marker (2A decision 3)

    public void testTruncatedSnapshotNeverReportsComplete() {
        ObjectNode book = exactFixture();
        book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_FIELD, true);
        book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_REASON_FIELD, "manualSnapshot fallback");
        ObjectNode result = query(book, emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}"));
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertFalse(result.path("complete").asBoolean());
        assertTrue(result.path("reason").asText(), result.path("reason").asText().contains("SOURCE_TRUNCATED"));
        assertTrue(result.path("source").path("truncated").asBoolean());
        assertEquals("manualSnapshot fallback", result.path("source").path("truncatedReason").asText());
        assertEquals("已命中的行仍应返回", 2, result.path("hits").size());
        assertTrue(result.path("pages").path("nextCursor").isNull());
        assertTrue(result.path("warnings").toString().contains("SOURCE_TRUNCATED"));
    }

    public void testTruncatedSnapshotNoMatchIsIncompleteNotAbsent() {
        ObjectNode book = bigFixture();
        book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_FIELD, true);
        ObjectNode result = query(book, emptyWhere("{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"NO-SUCH\"]}"));
        assertEquals("INCOMPLETE", result.path("status").asText());
        assertFalse("被裁剪的来源不能给出'不存在'的完整结论", result.path("complete").asBoolean());
        assertTrue(result.path("reason").asText().contains("SOURCE_TRUNCATED"));
        assertEquals(0L, result.path("totals").path("matched").asLong());
    }

    public void testTruncationMarkerMustBeBoolean() {
        ObjectNode book = exactFixture();
        book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_FIELD, "yes");
        try {
            query(book, emptyWhere("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"007\"]}"));
            fail("非布尔的截断标记必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_SPEC_INVALID"));
        }
    }
}
