package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;
import java.util.*;
import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * Q01/Q02/Q05 的契约证据（2026-12-03 全局查找筛选任务书）。
 *
 * 2026-12-03 阶段 0/1：本类断言"当前实现不具备全量查询能力"这一现状（RED characterization）：
 * 服务端工具注册表没有查询工具、未知查询工具被拒绝、唯一全量工具 build_dataset 只能整表返回。
 *
 * 2026-12-04 阶段 2A：查询能力已按决策一/二接线（普通聊天有界两段式 + 任务模式 query_rows），
 * 因此第 1 条断言改为"query_rows 已注册且仍然不存在任意 SQL/eval 工具"；第 2/3 条继续有效，
 * 用于证明"未知工具不会被执行"和"整表工具本身不能替代条件查询"。
 *
 * 纯离线：内存 snapshot，不连数据库、不连模型。
 */
public class WorkbookQueryGapRedTest extends TestCase {
    private static final String TARGET_A = "225A2330-010-001";
    private static final String TARGET_B = "225A2330-010-501";

    private static void putCell(ObjectNode row, int col, String value) {
        row.set(String.valueOf(col), obj().put("v", value).put("t", 1));
    }

    private static void putRow(ObjectNode cellData, int row, String id, String number, String amount) {
        ObjectNode line = obj();
        putCell(line, 0, id);
        putCell(line, 1, number);
        putCell(line, 2, amount);
        cellData.set(String.valueOf(row), line);
    }

    /**
     * 10049 行 × 3 列；目标编号只在 1-based 第 5002 行和第 10049 行（末尾）出现。
     * 声明容量故意写成 20000 行，用于证明"声明容量 != 有效范围"。
     */
    private ObjectNode bigSnapshot() {
        ObjectNode out = obj().put("id", "wb-large");
        ObjectNode cellData = obj();
        putRow(cellData, 0, "ID", "零组件编号", "数量");
        for (int row = 1; row < 10048; row++) {
            String number = row == 5001 ? TARGET_A : "F-" + row;
            putRow(cellData, row, "P" + row, number, String.valueOf(row));
        }
        putRow(cellData, 10048, "P-last", TARGET_B, "0");
        ObjectNode sheet = obj().put("id", "s1").put("name", "SSPL(IDEAL)")
            .put("rowCount", 20000).put("columnCount", 5);
        sheet.set("cellData", cellData);
        out.set("sheets", obj().set("s1", sheet));
        out.set("sheetOrder", arr().add("s1"));
        return out;
    }

    /** 1) 阶段 2A：query_rows 已注册；仍不存在任意 SQL/eval 类工具。 */
    public void testQueryRowsToolIsRegisteredWithoutArbitrarySqlTool() {
        assertTrue("阶段 2A 应注册只读查询工具", AgentPlan.TOOLS.contains("query_rows"));
        assertTrue(AgentPlan.READ_ONLY_TOOLS.contains("query_rows"));
        assertFalse(AgentPlan.WRITES.contains("query_rows"));
        for (String forbidden : Arrays.asList("sql", "eval", "expression", "find_in_workbook", "global_query")) {
            assertFalse("不得注册任意表达式/查询执行工具 " + forbidden, AgentPlan.TOOLS.contains(forbidden));
        }
    }

    /** 2) 运行期执行未知查询工具被明确拒绝，说明不存在"查完再回答"的执行入口。 */
    public void testUnknownQueryToolIsRejectedBeforeAnyExecution() {
        try {
            new AgentTools(null).execute(obj(), "find", obj().put("sheetId", "s1"), bigSnapshot());
            fail("未知查询工具不应被接受");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
            assertTrue("拒绝原因应指明未知工具，实际: " + expected.getMessage(),
                expected.getMessage().contains("未知服务端工具"));
        }
    }

    /** 3) 唯一全量取数路径 build_dataset 只能整表返回，且契约拒绝任何过滤参数。 */
    public void testOnlyFullRangeToolReturnsEveryRowAndRejectsFilterArguments() {
        JsonNode data = AgentTools.dataset(bigSnapshot(), obj().put("sheetId", "s1").put("range", "A1:C10049")
            .put("headerRow", true).put("includeHidden", true).put("includeFiltered", true)
            .put("formulaPolicy", "reject"));
        // 整表 10048 条数据行全部返回：没有任何"条件 -> 命中行"结构。
        assertEquals(10048, data.path("rows").size());
        assertTrue(data.path("rows").toString().contains(TARGET_A));
        assertTrue(data.path("rows").toString().contains(TARGET_B));
        assertFalse("build_dataset 不应偷偷具备过滤能力", data.has("hits"));

        // 计划契约层面同样拒绝 where：查询条件无法通过现有工具表达。
        ObjectNode plan = (ObjectNode) parse("{\"steps\":[{\"stepId\":\"D\",\"tool\":\"build_dataset\",\"dependsOn\":[],"
            + "\"inputBindings\":{\"sheetId\":\"s1\",\"range\":\"A1:C10049\",\"headerRow\":true,"
            + "\"includeHidden\":true,\"includeFiltered\":true,\"formulaPolicy\":\"reject\","
            + "\"where\":{\"and\":[]}},\"verificationRules\":[{\"type\":\"tool_success\"}]}],"
            + "\"acceptanceCriteria\":[{\"type\":\"step_succeeded\",\"stepId\":\"D\"}]}");
        try {
            AgentPlan.validateForRun(plan, bigSnapshot(), parse("[{\"sheetId\":\"s1\",\"range\":\"A1:C10049\"}]"),
                "s1", false, true);
            fail("build_dataset 不应接受 where/条件过滤参数");
        } catch (IllegalArgumentException expected) {
            assertTrue("应因非契约参数被拒绝，实际: " + expected.getMessage(),
                expected.getMessage().contains("非契约参数"));
        }
    }
}
