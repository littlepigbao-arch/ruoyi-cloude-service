package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.data.WorkbookQueryService;
import junit.framework.TestCase;
import static com.ruoyi.ai.agent.AgentJson.*;

/** P1-2：自然语言数量相加计划的 few-shot 必须完整、包含关键约束，且不放宽校验。 */
public class AgentPlanFewShotTest extends TestCase {
    public void testScalarQueryFewShotIsCompleteAndCautious() {
        String text = AgentPlan.scalarQueryFewShot();
        assertNotNull(text);
        for (String stepId : new String[]{"Q1", "S1", "Q2", "S2", "M", "W", "V"}) {
            assertTrue("示例缺少步骤 " + stepId, text.contains("\"stepId\":\"" + stepId + "\""));
        }
        assertTrue(text.contains("\"tool\":\"query_rows\""));
        assertTrue(text.contains("\"tool\":\"extract_scalar\""));
        assertTrue(text.contains("\"tool\":\"compute_scalar\""));
        assertTrue(text.contains("\"tool\":\"apply_actions\""));
        assertTrue(text.contains("\"tool\":\"verify_result\""));
        assertTrue(text.contains("hits.0.values.数量"));
        assertTrue("必须说明数量是列值而非命中行数", text.contains("数量是列值、不是命中行数"));
        assertTrue("必须限制只有命中恰好 1 条才允许 hits.0.values", text.contains("只有命中恰好 1 条"));
        assertTrue(text.contains("\"kind\":\"matches_write\""));
        assertTrue("示例应控制上下文预算", text.length() < 4000);
    }

    public void testActualFewShotQ1ExecutesWithRealQueryKernel() {
        assertActualQueryExecutes("Q1", "功能A", 11, 2);
    }

    public void testActualFewShotQ2ExecutesWithRealQueryKernel() {
        assertActualQueryExecutes("Q2", "功能B", 7, 3);
    }

    private void assertActualQueryExecutes(String stepId, String function, int quantity, int row) {
        String example = AgentPlan.scalarQueryFewShot();
        int begin = example.indexOf("{\"goal\"");
        int end = example.lastIndexOf('}');
        assertTrue("实际 few-shot 必须包含完整 JSON", begin >= 0 && end > begin);
        JsonNode plan = parse(example.substring(begin, end + 1));
        JsonNode query = null;
        for (JsonNode step : plan.path("steps")) {
            if (stepId.equals(step.path("stepId").asText())) query = step.path("inputBindings");
        }
        assertNotNull("实际示例缺少 " + stepId, query);
        ObjectNode snapshot = (ObjectNode) parse("{\"sheetOrder\":[\"s1\"],\"sheets\":{\"s1\":{\"id\":\"s1\",\"name\":\"功能数据\",\"rowCount\":3,\"columnCount\":2,\"cellData\":{"
            + "\"0\":{\"0\":{\"v\":\"功能\"},\"1\":{\"v\":\"数量\"}},"
            + "\"1\":{\"0\":{\"v\":\"功能A\"},\"1\":{\"v\":11}},"
            + "\"2\":{\"0\":{\"v\":\"功能B\"},\"1\":{\"v\":7}}}}}}");
        String before = snapshot.toString();
        // Execute the unmodified bindings parsed from the real example, not a hand-corrected spec.
        ObjectNode result = WorkbookQueryService.execute(snapshot, query);
        assertEquals("COMPLETE", result.path("status").asText());
        assertTrue(result.path("complete").asBoolean());
        assertEquals(1, result.path("totals").path("matched").asInt());
        assertEquals(1, result.path("hits").size());
        JsonNode hit = result.path("hits").get(0);
        assertEquals("s1", hit.path("sheetId").asText());
        assertEquals(row, hit.path("row").asInt());
        assertEquals(function, hit.path("matchedValue").asText());
        assertEquals(quantity, hit.path("values").path("数量").asInt());
        assertEquals(1, query.path("headerRow").asInt());
        assertFalse(query.path("where").path("column").has("headerRow"));
        assertEquals("示例查询不得修改源快照", before, snapshot.toString());
    }
}
