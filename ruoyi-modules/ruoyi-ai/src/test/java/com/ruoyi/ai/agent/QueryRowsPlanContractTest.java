package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 2A 决策二：query_rows 的准入契约与只读计划判定（纯离线，不建计划、不连库）。
 */
public class QueryRowsPlanContractTest extends TestCase {

    private ObjectNode snapshot() {
        ObjectNode sheet = obj().put("id", "s").put("name", "Orders").put("rowCount", 20).put("columnCount", 10);
        sheet.set("cellData", obj());
        ObjectNode out = obj();
        ObjectNode sheets = obj();
        sheets.set("s", sheet);
        out.set("sheets", sheets);
        out.set("sheetOrder", arr().add("s"));
        return out;
    }

    private ObjectNode readOnlyPlan() {
        return (ObjectNode) parse("{\"steps\":[{\"stepId\":\"Q\",\"tool\":\"query_rows\",\"dependsOn\":[],"
            + "\"inputBindings\":{\"sheetIds\":[\"s\"],\"where\":{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"x\"]}},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]}],"
            + "\"acceptanceCriteria\":[{\"type\":\"step_succeeded\",\"stepId\":\"Q\"}]}");
    }

    private ObjectNode writePlan(String tool) {
        return (ObjectNode) parse("{\"steps\":["
            + "{\"stepId\":\"W\",\"tool\":\"" + tool + "\",\"dependsOn\":[],\"inputBindings\":{\"overwrite\":\"empty-only\","
            + "\"actions\":[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\",\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},\"value\":11}]},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]},"
            + "{\"stepId\":\"V\",\"tool\":\"verify_result\",\"dependsOn\":[\"W\"],"
            + "\"inputBindings\":{\"write\":{\"$step\":\"W\"},\"sheetId\":\"s\",\"range\":\"B2\",\"kind\":\"non_empty\"},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]}],"
            + "\"acceptanceCriteria\":[{\"type\":\"step_succeeded\",\"stepId\":\"W\"},{\"type\":\"step_succeeded\",\"stepId\":\"V\"}]}");
    }

    private ObjectNode mixedPlan() {
        return (ObjectNode) parse("{\"steps\":["
            + "{\"stepId\":\"Q\",\"tool\":\"query_rows\",\"dependsOn\":[],"
            + "\"inputBindings\":{\"where\":{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"x\"]}},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]},"
            + "{\"stepId\":\"W\",\"tool\":\"apply_actions\",\"dependsOn\":[\"Q\"],\"inputBindings\":{\"overwrite\":\"empty-only\","
            + "\"actions\":[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\",\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},\"value\":11}]},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]},"
            + "{\"stepId\":\"V\",\"tool\":\"verify_result\",\"dependsOn\":[\"W\"],"
            + "\"inputBindings\":{\"write\":{\"$step\":\"W\"},\"sheetId\":\"s\",\"range\":\"B2\",\"kind\":\"non_empty\"},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]}],"
            + "\"acceptanceCriteria\":[{\"type\":\"step_succeeded\",\"stepId\":\"Q\"},"
            + "{\"type\":\"step_succeeded\",\"stepId\":\"W\"},{\"type\":\"step_succeeded\",\"stepId\":\"V\"}]}");
    }

    private void admit(JsonNode plan) {
        AgentPlan.validateForRun(plan, snapshot(), arr(), "s", false, true);
    }

    private void reject(JsonNode plan, String expectedCode) {
        try {
            admit(plan);
            fail("计划不应通过准入: " + expectedCode);
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
            assertTrue("期望包含 " + expectedCode + "，实际: " + expected.getMessage(),
                expected.getMessage().contains(expectedCode));
        }
    }

    public void testQueryRowsIsRegisteredOnlyAsReadTool() {
        assertTrue(AgentPlan.TOOLS.contains("query_rows"));
        assertFalse(AgentPlan.WRITES.contains("query_rows"));
        assertTrue(AgentPlan.READ_ONLY_TOOLS.contains("query_rows"));
        assertFalse(AgentPlan.READ_ONLY_TOOLS.contains("apply_actions"));
        assertFalse(AgentPlan.READ_ONLY_TOOLS.contains("write_result"));
    }

    public void testReadOnlyQueryPlanAdmitsWithEmptyWriteScopes() {
        admit(readOnlyPlan());
        assertTrue(AgentPlan.isReadOnlyPlan(readOnlyPlan()));
        assertTrue(AgentPlan.queryContract().contains("query_rows"));
        assertTrue(AgentPlan.queryContract().contains("INCOMPLETE"));
    }

    public void testQueryRowsSpecWhitelistRejectsUnknownField() {
        ObjectNode plan = readOnlyPlan();
        ((ObjectNode) plan.path("steps").get(0).path("inputBindings")).put("sql", "select * from x");
        reject(plan, "非契约参数");
    }

    public void testQueryRowsRequiresWhere() {
        ObjectNode plan = readOnlyPlan();
        ObjectNode input = (ObjectNode) plan.path("steps").get(0).path("inputBindings");
        input.remove("where");
        reject(plan, "缺少 where");
    }

    public void testWritePlanWithoutAuthorizationStillRejected() {
        reject(writePlan("apply_actions"), "WRITE_SCOPE_REQUIRED");
    }

    public void testMixedReadWritePlanFallsBackToWriteContract() {
        reject(mixedPlan(), "WRITE_SCOPE_REQUIRED");
        assertFalse(AgentPlan.isReadOnlyPlan(mixedPlan()));
    }

    public void testIsReadOnlyPlanRejectsEmptyOrUnknownTools() {
        assertFalse(AgentPlan.isReadOnlyPlan(obj()));
        ObjectNode unknown = (ObjectNode) parse("{\"steps\":[{\"tool\":\"eval\"}]}");
        assertFalse(AgentPlan.isReadOnlyPlan(unknown));
        ObjectNode readsOnly = (ObjectNode) parse("{\"steps\":[{\"tool\":\"query_rows\"},"
            + "{\"tool\":\"get_workbook_catalog\"},{\"tool\":\"read_range\"}]}");
        assertTrue(AgentPlan.isReadOnlyPlan(readsOnly));
    }
}
