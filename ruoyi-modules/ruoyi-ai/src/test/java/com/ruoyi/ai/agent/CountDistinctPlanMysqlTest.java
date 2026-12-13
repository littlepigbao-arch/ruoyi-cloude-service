package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;

import java.lang.reflect.Method;
import java.util.UUID;

import static com.ruoyi.ai.agent.AgentJson.*;

/** Exercise the scheduler, real isolated MySQL draft CAS and saved-draft verification. */
public class CountDistinctPlanMysqlTest extends TestCase {
    public void testCountComponentNamesAndSaveExistingResultSheet() throws Exception {
        try (A1TestFixture fixture = new A1TestFixture()) {
            try {
                runScenario(fixture);
            } finally {
                fixture.runs.destroy();
            }
        }
    }

    private void runScenario(A1TestFixture fixture) throws Exception {
        AgentStore store = new AgentStore(fixture.db);
        ControlledWriteService controlled = new ControlledWriteService(
            store, fixture.guard, fixture.workbooks, fixture.versions, fixture.tx.getTransactionManager());
        A1TestFixture.inject(fixture.guard, "enabled", true);
        A1TestFixture.inject(controlled, "enabled", true);
        A1TestFixture.inject(fixture.runs, "controlled", controlled);
        A1TestFixture.inject(fixture.runs, "queryRowsEnabled", true);
        A1TestFixture.inject(fixture.runs, "timeoutMs", 900000L);

        ObjectNode snapshot = obj().put("id", "component-count");
        snapshot.set("sheetOrder", arr().add("source").add("target"));
        ObjectNode sheets = snapshot.with("sheets");
        ObjectNode source = sheets.putObject("source").put("id", "source").put("name", "SSPL(CPC)")
            .put("rowCount", 6000).put("columnCount", 8);
        ObjectNode cells = source.putObject("cellData");
        cells.putObject("0").putObject("3").put("v", "零组件名称").put("t", 1);
        cells.putObject("1").putObject("3").put("v", "系统 A").put("t", 1);
        cells.putObject("2").putObject("3").put("v", "系统 A").put("t", 1);
        cells.putObject("3").putObject("3").put("v", " ").put("t", 1);
        cells.putObject("5010").putObject("3").put("v", "系统 B").put("t", 1);
        sheets.putObject("target").put("id", "target").put("name", "工作表1")
            .put("rowCount", 10).put("columnCount", 8).putObject("cellData");
        long workbook = fixture.seed(snapshot.toString());
        ObjectNode ws = fixture.runs.workspace(workbook, 1);
        ObjectNode request = obj().put("requestId", UUID.randomUUID().toString()).put("workbookId", workbook)
            .put("branchId", ws.path("branchId").asLong()).put("goal", "统计 SSPL(CPC) 中零组件名称的种数并写入工作表1")
            .put("expectedRevision", ws.path("revision").asText()).put("loadedRevision", ws.path("loadedRevision").asText())
            .put("expectedDraftVersion", ws.path("draftVersion").asLong()).put("expectedBranchVersion", ws.path("branchVersion").asLong())
            .put("activeSheetId", "target").put("allowOverwrite", false);
        request.set("writeScopes", arr().add(obj().put("sheetId", "target").put("range", "A1")));
        String runId = fixture.runs.create(request, 1).path("runId").asText();
        fixture.tx.execute(tx -> {
            fixture.guard.lock(workbook, 1L);
            ObjectNode run = store.locked(runId);
            run.set("plan", plan());
            run.put("planVersion", 1).put("stepIndex", 0).put("status", "EXECUTING");
            store.save(run);
            return null;
        });

        Method advance = AgentRunService.class.getDeclaredMethod("advance", ObjectNode.class);
        advance.setAccessible(true);
        advance(fixture, store, advance, workbook, runId);
        assertEquals(2, fixture.runs.get(runId, 1).path("outputs").path("D").intValue());
        assertNull(fixture.status(workbook).get("workingState"));
        advance(fixture, store, advance, workbook, runId);
        ObjectNode pending = fixture.runs.get(runId, 1);
        ObjectNode manifest = fixture.runs.claimControlled(runId, 1, obj().put("transportVersion", 2)
            .put("clientId", "component-count-test").put("fencingToken", pending.path("fencingToken").asLong()));
        ObjectNode receipt = obj().put("transportVersion", 2).put("callId", manifest.path("callId").asText())
            .put("claimToken", manifest.path("claimToken").asText()).put("argsHash", manifest.path("argsHash").asText())
            .put("fencingToken", manifest.path("fencingToken").asLong()).put("ok", true);
        receipt.set("cells", arr().add(obj().put("sheetId", "target").put("row", 0).put("column", 0)
            .put("formula", "").put("value", 2)));
        assertEquals("SAVED", fixture.runs.receiptControlled(runId, 1, receipt).path("persistenceStatus").asText());
        JsonNode saved = parse(String.valueOf(fixture.status(workbook).get("content")));
        JsonNode result = saved.path("sheets").path("target").path("cellData").path("0").path("0");
        assertEquals(2, result.path("v").intValue());
        assertEquals(2, result.path("t").intValue());
        assertEquals(source, saved.path("sheets").path("source"));
        advance(fixture, store, advance, workbook, runId);
        assertEquals("SUCCEEDED", fixture.runs.get(runId, 1).path("plan").path("steps").get(2).path("status").asText());
        advance(fixture, store, advance, workbook, runId);
        assertEquals("COMPLETED", fixture.runs.get(runId, 1).path("status").asText());
    }

    private static void advance(A1TestFixture fixture, AgentStore store, Method advance, long workbook, String runId) {
        fixture.tx.execute(tx -> {
            fixture.guard.lock(workbook, 1L);
            ObjectNode run = store.locked(runId);
            try {
                advance.invoke(fixture.runs, run);
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException(exception);
            }
            store.save(run);
            return null;
        });
    }

    private static ObjectNode plan() {
        ObjectNode count = step("D", "count_distinct", "统计非空名称的种数");
        count.set("inputBindings", obj().put("sheetId", "source").put("columnName", "零组件名称").put("headerRow", 1));
        ObjectNode write = step("W", "apply_actions", "写入工作表1", "D");
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setCell");
        action.set("target", obj().put("sheetId", "target").put("range", "A1"));
        action.set("value", obj().put("$step", "D"));
        write.set("inputBindings", obj().put("overwrite", "empty-only").set("actions", arr().add(action)));
        ObjectNode verify = step("V", "verify_result", "复核工作表1", "W");
        verify.set("inputBindings", obj().put("sheetId", "target").put("range", "A1").put("kind", "matches_write")
            .set("write", obj().put("$step", "W")));
        ObjectNode plan = obj();
        plan.set("steps", arr().add(count).add(write).add(verify));
        plan.set("acceptanceCriteria", arr().add(obj().put("type", "step_succeeded").put("stepId", "D"))
            .add(obj().put("type", "step_succeeded").put("stepId", "W"))
            .add(obj().put("type", "step_succeeded").put("stepId", "V")));
        return plan;
    }

    private static ObjectNode step(String id, String tool, String objective, String... dependencies) {
        ObjectNode step = obj().put("stepId", id).put("tool", tool).put("objective", objective).put("executionMode", "fixed");
        com.fasterxml.jackson.databind.node.ArrayNode dependsOn = arr();
        for (String dependency : dependencies) {
            dependsOn.add(dependency);
        }
        step.set("dependsOn", dependsOn);
        step.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        return step;
    }
}
