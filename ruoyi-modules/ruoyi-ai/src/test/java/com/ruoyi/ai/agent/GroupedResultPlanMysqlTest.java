package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.UUID;

import static com.ruoyi.ai.agent.AgentJson.*;

/** Run the actual queued planner and controlled write against the isolated workbook database. */
public class GroupedResultPlanMysqlTest extends TestCase {
    private static final String GOAL =
        "帮我统计一下SSPL(CPC)中零组件名称一共有多少种，然后将每一种名称的数量整理出来写到工作表1中";

    private enum Scenario { EMPTY, CONFIRM, CANCEL, LEGACY_PAUSED, STALE_FENCE }

    public void testGroupQuantitiesAndVerifySavedResult() throws Exception {
        runScenario(Scenario.EMPTY);
    }

    public void testConfirmOverwriteContinuesSameRunAfterWrongTokenRejected() throws Exception {
        runScenario(Scenario.CONFIRM);
    }

    public void testCancelOverwriteKeepsOriginalValueAndReleasesLease() throws Exception {
        runScenario(Scenario.CANCEL);
    }

    public void testConfirmLegacyPausedRunRenewsExpiredLeaseAndVerifiesResult() throws Exception {
        runScenario(Scenario.LEGACY_PAUSED);
    }

    public void testChangedLeaseFenceRejectsWaitingConfirmation() throws Exception {
        runScenario(Scenario.STALE_FENCE);
    }

    private void runScenario(Scenario scenario) throws Exception {
        try (A1TestFixture fixture = new A1TestFixture()) {
            try {
                exercise(fixture, scenario);
            } finally {
                fixture.runs.destroy();
            }
        }
    }

    private void exercise(A1TestFixture fixture, Scenario scenario) throws Exception {
        String module = System.getProperty("a1.module", System.getProperty("basedir", "."));
        String ddl = new String(Files.readAllBytes(Paths.get(module, "sql", "ai_agent_controlled_write_v2.sql")),
            StandardCharsets.UTF_8);
        fixture.db.execute(ddl.replaceAll("(?m)^--[^\\r\\n]*", "").trim());
        AgentStore store = new AgentStore(fixture.db);
        ControlledWriteService writes = new ControlledWriteService(
            store, fixture.guard, fixture.workbooks, fixture.versions, fixture.tx.getTransactionManager());
        for (String field : new String[]{"enabled", "b8EffectEnabled", "b9ResultEnabled"}) {
            A1TestFixture.inject(writes, field, true);
        }
        A1TestFixture.inject(fixture.guard, "enabled", true);
        A1TestFixture.inject(fixture.runs, "controlled", writes);
        A1TestFixture.inject(fixture.runs, "businessTools", true);
        A1TestFixture.inject(fixture.runs, "queryRowsEnabled", true);
        A1TestFixture.inject(fixture.runs, "timeoutMs", 900000L);
        A1TestFixture.inject(fixture.runs, "complexTimeoutMs", 1800000L);
        A1TestFixture.inject(fixture.runs, "tokenLimit", 60000);
        A1TestFixture.inject(fixture.runs, "contextLimit", 24000);

        ObjectNode snapshot = snapshot();
        if (scenario != Scenario.EMPTY) {
            ((ObjectNode)snapshot.at("/sheets/target/cellData")).putObject("0").putObject("0").put("v", 73).put("t", 2);
        }
        long workbook = fixture.seed(snapshot.toString());
        ObjectNode workspace = fixture.runs.workspace(workbook, 1);
        ObjectNode request = obj().put("requestId", UUID.randomUUID().toString()).put("goal", GOAL)
            .put("workbookId", workbook).put("branchId", workspace.path("branchId").asLong())
            .put("expectedRevision", workspace.path("revision").asText())
            .put("loadedRevision", workspace.path("loadedRevision").asText())
            .put("expectedDraftVersion", workspace.path("draftVersion").asLong())
            .put("expectedBranchVersion", workspace.path("branchVersion").asLong())
            .put("activeSheetId", "source").put("scopeMode", "workbook").put("allowOverwrite", false);
        request.set("writeScopes", arr().add(obj().put("sheetId", "source").put("range", "A1:H20"))
            .add(obj().put("sheetId", "target").put("range", "A1:H10")));
        String runId = text(fixture.runs.create(request, 1), "runId");
        Method advance = AgentRunService.class.getDeclaredMethod("advance", ObjectNode.class);
        advance.setAccessible(true);
        if (scenario == Scenario.LEGACY_PAUSED) {
            fixture.tx.execute(tx -> {
                fixture.guard.lock(workbook, 1L);
                ObjectNode previous = store.locked(runId);
                previous.put("status", "PAUSED").put("deadline", 1L)
                    .put("message", "计划未生成或未通过验证：WRITE_POLICY_DENIED: 目标已有内容");
                store.event(previous, "PAUSED", text(previous, "message"));
                store.save(previous);
                assertEquals(1, fixture.db.update("update ai_agent_lease set expires_at=1 where run_id=?", runId));
                return null;
            });
        }
        advance(fixture, store, advance, workbook, runId);
        ObjectNode planned = fixture.runs.get(runId, 1);
        JsonNode approval = planned.path("overwriteRequest");
        if (scenario != Scenario.EMPTY) {
            assertEquals(scenario == Scenario.LEGACY_PAUSED ? "PAUSED" : "WAITING_USER", text(planned, "status"));
            assertFalse(planned.has("call"));
            assertNoWrite(fixture, workbook, runId);
            assertEquals("工作表1", text(approval, "sheetName"));
            assertEquals("A1:B3", text(approval, "range"));
            assertEquals(1, approval.path("occupiedCount").asInt());
            String token = text(approval, "token");
            if (scenario == Scenario.STALE_FENCE) {
                long newFence = planned.path("fencingToken").asLong() + 5;
                assertEquals(1, fixture.db.update("update ai_agent_lease set fencing_token=? where run_id=?", newFence, runId));
                try {
                    fixture.runs.confirmOverwrite(runId, 1, obj().put("token", token));
                    fail("stale fence accepted");
                } catch (IllegalArgumentException expected) {
                    assertTrue(expected.getMessage(), expected.getMessage().contains("租约"));
                }
                assertEquals(newFence, fixture.db.queryForObject(
                    "select fencing_token from ai_agent_lease where run_id=?", Long.class, runId).longValue());
                assertEquals("WAITING_USER", text(fixture.runs.get(runId, 1), "status"));
                assertNoWrite(fixture, workbook, runId);
                fixture.runs.cancel(runId, 1);
                return;
            }
            if (scenario == Scenario.CANCEL) {
                assertEquals("CANCELLED", text(fixture.runs.cancel(runId, 1), "status"));
                assertEquals(0, fixture.db.queryForObject("select count(*) from ai_agent_lease where run_id=?",
                    Integer.class, runId).intValue());
                assertNoWrite(fixture, workbook, runId);
                return;
            }
            if (scenario == Scenario.CONFIRM) {
                try {
                    fixture.runs.confirmOverwrite(runId, 1, obj().put("token", token + "-invalid"));
                    fail("invalid confirmation accepted");
                } catch (IllegalArgumentException expected) {
                    assertEquals("WAITING_USER", text(fixture.runs.get(runId, 1), "status"));
                    assertNoWrite(fixture, workbook, runId);
                }
            }
            long originalFence = planned.path("fencingToken").asLong();
            planned = fixture.runs.confirmOverwrite(runId, 1, obj().put("token", token));
            assertEquals(runId, text(planned, "runId"));
            assertFalse(planned.has("overwriteRequest"));
            if (scenario == Scenario.LEGACY_PAUSED) {
                assertTrue(planned.path("fencingToken").asLong() > originalFence);
                assertTrue(planned.path("deadline").asLong() > System.currentTimeMillis());
                assertEquals(1, fixture.db.queryForObject(
                    "select count(*) from ai_agent_lease where run_id=? and fencing_token=? and expires_at>?",
                    Integer.class, runId, planned.path("fencingToken").asLong(), System.currentTimeMillis()).intValue());
            }
        }
        assertEquals(planned.path("message").asText(), "EXECUTING", planned.path("status").asText());
        assertTrue(planned.path("deadline").asLong() >= planned.path("startedAt").asLong() + 1800000L);
        assertEquals(0, planned.path("modelCalls").asInt());
        JsonNode steps = planned.path("plan").path("steps");
        assertEquals(4, steps.size());
        assertEquals("build_dataset", steps.get(0).path("tool").asText());
        assertEquals("aggregate_table", steps.get(1).path("tool").asText());
        assertEquals("write_result", steps.get(2).path("tool").asText());
        assertEquals("verify_result", steps.get(3).path("tool").asText());
        for (int index : new int[]{2, 3}) {
            JsonNode bindings = steps.get(index).path("inputBindings");
            assertEquals("target", bindings.path("sheetId").asText());
            assertEquals("A1:B3", bindings.path("range").asText());
        }
        ObjectNode pending = planned;
        for (int i = 0; i < 3; i++) {
            pending = advance(fixture, store, advance, workbook, runId);
            assertEquals(pending.path("lastError").asText(), "EXECUTING", pending.path("status").asText());
        }
        assertEquals("PENDING", pending.path("call").path("status").asText());
        assertNull(fixture.status(workbook).get("workingState"));
        ObjectNode manifest = fixture.runs.claimControlled(runId, 1, obj().put("transportVersion", 2)
            .put("clientId", "grouped-quantity-test").put("fencingToken", pending.path("fencingToken").asLong()));
        assertEquals(6, manifest.path("cells").size());
        ObjectNode receipt = obj().put("transportVersion", 2).put("ok", true);
        for (String key : new String[]{"callId", "effectId", "claimToken", "argsHash", "fencingToken"}) {
            receipt.set(key, manifest.path(key));
        }
        ArrayNode readback = receipt.putArray("cells");
        for (JsonNode cell : manifest.path("cells")) {
            assertEquals("target", text(cell, "sheetId"));
            readback.addObject().put("sheetId", "target").put("row", cell.path("row").asInt())
                .put("column", cell.path("column").asInt()).put("formula", "").set("value", cell.path("value"));
        }
        assertEquals("SAVED", fixture.runs.receiptControlled(runId, 1, receipt).path("persistenceStatus").asText());
        JsonNode saved = parse(String.valueOf(fixture.status(workbook).get("content"))).path("sheets");
        assertEquals(snapshot.path("sheets").path("source"), saved.path("source"));
        JsonNode result = saved.path("target").path("cellData");
        assertEquals(3, result.size());
        assertEquals("零组件名称", result.at("/0/0/v").asText());
        assertEquals("数量", result.at("/0/1/v").asText());
        assertEquals("系统 A", result.at("/1/0/v").asText());
        assertEquals(7, result.at("/1/1/v").intValue());
        assertEquals("系统 B", result.at("/2/0/v").asText());
        assertEquals(9, result.at("/2/1/v").intValue());
        ObjectNode verified = advance(fixture, store, advance, workbook, runId);
        assertEquals(verified.path("lastError").asText(), "SUCCEEDED", verified.at("/plan/steps/3/status").asText());
        assertEquals("COMPLETED", advance(fixture, store, advance, workbook, runId).path("status").asText());
        if (scenario == Scenario.CONFIRM) {
            try {
                fixture.runs.confirmOverwrite(runId, 1, obj().put("token", text(approval, "token")));
                fail("replayed confirmation accepted");
            } catch (IllegalArgumentException expected) {
                assertEquals("COMPLETED", text(fixture.runs.get(runId, 1), "status"));
            }
            assertEquals(1, fixture.db.queryForObject("select count(*) from ai_agent_effect where run_id=?",
                Integer.class, runId).intValue());
            assertEquals(saved, parse(String.valueOf(fixture.status(workbook).get("content"))).path("sheets"));
        }
    }

    private static void assertNoWrite(A1TestFixture fixture, long workbook, String runId) {
        java.util.Map<String, Object> state = fixture.status(workbook);
        assertNull(state.get("workingState"));
        assertEquals(73, parse(String.valueOf(state.get("content"))).at("/sheets/target/cellData/0/0/v").intValue());
        assertEquals(0, fixture.db.queryForObject("select count(*) from ai_agent_tool_call where run_id=?",
            Integer.class, runId).intValue());
    }

    private static ObjectNode advance(A1TestFixture fixture, AgentStore store, Method method, long workbook, String runId) {
        return fixture.tx.execute(tx -> {
            fixture.guard.lock(workbook, 1L);
            ObjectNode run = store.locked(runId);
            try {
                method.invoke(fixture.runs, run);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e.getCause());
            }
            store.save(run);
            return run;
        });
    }

    private static ObjectNode runFor(ObjectNode snapshot) {
        ObjectNode run = obj().put("goal", GOAL);
        run.set("expectedSnapshot", snapshot);
        return run;
    }

    public void testOnlyClearGroupedRequestsAreHandled() {
        ObjectNode run = runFor(snapshot());
        assertNull(GroupedQuantityPlan.tryBuild(run.put("goal", "统计SSPL(CPC)中零组件名称有多少种，写入工作表1")));
        assertNull(GroupedQuantityPlan.tryBuild(run.put("goal", GOAL + "的C5")));
        assertNotNull(GroupedQuantityPlan.tryBuild(run.put("goal", "帮我汇总SSPL(CPC)中每种零组件名称的数量，写入工作表1")));
        run.putArray("constraints").add("只统计可见行");
        assertNull(GroupedQuantityPlan.tryBuild(run));
    }

    public void testUnapprovedOverwriteIsDenied() {
        ObjectNode snapshot = snapshot();
        ((ObjectNode)snapshot.at("/sheets/target/cellData")).putObject("1").putObject("1").put("v", 23);
        ObjectNode run = runFor(snapshot);
        JsonNode plan = ResultPlan.admissionCopy(GroupedQuantityPlan.tryBuild(run), true);
        try {
            AgentPlan.validateForRun(plan, snapshot, arr().add(obj().put("sheetId", "target").put("range", "A1:B3")),
                "source", false, true, false, false, false, false, false, false, false, false, false, "");
            fail("occupied target accepted");
        } catch (IllegalArgumentException denied) {
            assertTrue(denied.getMessage(), denied.getMessage().contains("WRITE_POLICY_DENIED"));
        }
        assertEquals(23, snapshot.at("/sheets/target/cellData/1/1/v").intValue());
    }

    public void testDuplicateHeadersAndOversizedResultsAreRejected() {
        ObjectNode snapshot = snapshot();
        ObjectNode source = (ObjectNode)snapshot.at("/sheets/source");
        ObjectNode cells = (ObjectNode)source.path("cellData");
        ((ObjectNode)cells.get("0")).putObject("7").put("v", "数量");
        try {
            GroupedQuantityPlan.tryBuild(runFor(snapshot));
            fail("duplicate quantity");
        } catch (IllegalArgumentException duplicate) {
            assertTrue(duplicate.getMessage().contains("重复"));
        }
        ((ObjectNode)cells.get("0")).remove("7");
        source.put("rowCount", 501);
        for (int i = 1; i <= 500; i++) addRow(cells, i, "名称" + i, 1);
        try {
            GroupedQuantityPlan.tryBuild(runFor(snapshot));
            fail("over budget");
        } catch (IllegalArgumentException budget) {
            assertTrue(budget.getMessage().contains("RESULT_WRITE_BUDGET"));
        }
    }

    public void testMalformedDatasetReferenceIdentifiesField() {
        ObjectNode action = obj().put("type", "setValues").put("sheetId", "target").put("range", "A1");
        action.putObject("values").put("$step", "G");
        try {
            WriteManifest.create(snapshot(), arr().add(action), arr().add(obj().put("sheetId", "target").put("range", "A1")),
                "target", "empty-only", false);
            fail("invalid reference");
        } catch (IllegalArgumentException invalid) {
            assertTrue(invalid.getMessage(), invalid.getMessage().contains("actions[0].values"));
        }
    }

    private static ObjectNode snapshot() {
        ObjectNode snapshot = obj().put("id", "component-quantities");
        snapshot.set("sheetOrder", arr().add("source").add("target"));
        ObjectNode sheets = snapshot.putObject("sheets");
        ObjectNode cells = sheets.putObject("source").put("id", "source").put("name", "SSPL(CPC)")
            .put("rowCount", 20).put("columnCount", 8).putObject("cellData");
        ObjectNode header = cells.putObject("0");
        String[] columns = {"层次", "零组件号", "版次", "零组件名称", "数量", "选项相关", "备注"};
        for (int i = 0; i < columns.length; i++) {
            header.putObject(String.valueOf(i)).put("v", columns[i]).put("t", 1);
        }
        addRow(cells, 1, "系统 A", 2);
        addRow(cells, 2, "系统 B", 9);
        addRow(cells, 3, " ", 50);
        cells.putObject("10").putObject("7").put("v", 15).put("t", 2);
        addRow(cells, 12, "系统 A", 5);
        sheets.putObject("target").put("id", "target").put("name", "工作表1")
            .put("rowCount", 10).put("columnCount", 8).putObject("cellData");
        return snapshot;
    }

    private static void addRow(ObjectNode cells, int index, String name, int quantity) {
        ObjectNode row = cells.putObject(String.valueOf(index));
        row.putObject("3").put("v", name).put("t", 1);
        row.putObject("4").put("v", quantity).put("t", 2);
    }
}
