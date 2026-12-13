package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.service.LlmClient;
import com.ruoyi.ai.service.LlmResponse;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static com.ruoyi.ai.agent.AgentJson.*;

/** Opt-in isolated MySQL replay using an exported copy of the workbook snapshot. */
public class LargeWorkbookPlanIT extends TestCase {
    private static final String PRESSURE = "机上功能试验--座舱压力调节系统";
    private static final String CALL = "机上功能试验-选择呼叫系统";
    private static final String GOAL = "将SSPL(CPC)表中" + PRESSURE + "的数量加上" + CALL + "的数量，然后写入到H11中";

    public void testPlanSaveAndReloadOnlyH11() throws Exception {
        String path = System.getProperty("agent.largeWorkbook.snapshot");
        assertNotNull("Supply an exported copy with -Dagent.largeWorkbook.snapshot", path);
        String source = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
        ObjectNode before = (ObjectNode) parse(source.startsWith("\uFEFF") ? source.substring(1) : source);
        String sheet = "";
        for (JsonNode candidate : before.path("sheets")) {
            if ("SSPL(CPC)".equals(candidate.path("name").asText())) sheet = candidate.path("id").asText();
        }
        assertFalse(sheet.isEmpty());
        assertEquals(PRESSURE, cell(before, sheet, 3, 3).path("v").asText());
        assertEquals(CALL, cell(before, sheet, 8, 3).path("v").asText());
        assertEquals(6, cell(before, sheet, 3, 4).path("v").intValue());
        assertEquals(9, cell(before, sheet, 8, 4).path("v").intValue());
        ObjectNode original = (ObjectNode) cell(before, sheet, 10, 7);
        assertEquals(15, original.path("v").intValue());
        original.remove(java.util.Arrays.asList("v", "t"));
        String plannedResponse = response(sheet);

        try (A1TestFixture fixture = new A1TestFixture()) {
            try {
                AgentRunService runs = fixture.runs;
                AgentStore store = new AgentStore(fixture.db);
                A1TestFixture.inject(fixture.guard, "enabled", true);
                A1TestFixture.inject(runs, "queryRowsEnabled", true);
                A1TestFixture.inject(runs, "contextLimit", 24000);
                A1TestFixture.inject(runs, "tokenLimit", 60000);
                A1TestFixture.inject(runs, "timeoutMs", 900000L);
                A1TestFixture.inject(runs, "llm", new LlmClient() {
                    @Override
                    public LlmResponse chat(List<Map<String, String>> messages) {
                        JsonNode prompt = parse(messages.get(1).get("content"));
                        require(GOAL.equals(prompt.path("goal").asText()), "Unexpected model goal");
                        require(prompt.path("catalog").size() == 4, "Expected all four catalog entries");
                        LlmResponse result = new LlmResponse();
                        result.setContent(plannedResponse);
                        result.setTotalTokens(17);
                        return result;
                    }
                });
                ControlledWriteService writes = new ControlledWriteService(
                    store, fixture.guard, fixture.workbooks, fixture.versions, fixture.tx.getTransactionManager());
                A1TestFixture.inject(writes, "enabled", true);
                A1TestFixture.inject(runs, "controlled", writes);

                long book = fixture.seed(before.toString());
                ObjectNode workspace = runs.workspace(book, 1);
                ObjectNode request = obj().put("workbookId", book).put("branchId", workspace.path("branchId").asLong())
                    .put("expectedRevision", workspace.path("revision").asText())
                    .put("loadedRevision", workspace.path("loadedRevision").asText())
                    .put("expectedBranchVersion", workspace.path("branchVersion").asLong())
                    .put("expectedDraftVersion", workspace.path("draftVersion").asLong())
                    .put("requestId", UUID.randomUUID().toString()).put("goal", GOAL)
                    .put("activeSheetId", sheet).put("scopeMode", "workbook");
                request.set("writeScopes", workbookScopes(before));
                long start = System.nanoTime();
                ObjectNode created = runs.create(request, 1);
                String id = created.path("runId").asText();
                reportState(fixture, id, "created", start);
                ObjectNode pending = waitFor(runs, id, r -> "PENDING".equals(r.path("call").path("status").asText()));
                reportState(fixture, id, "plan-ready/pending", start);
                ObjectNode manifest = runs.claimControlled(id, 1, obj().put("clientId", "large-workbook-it")
                    .put("fencingToken", pending.path("fencingToken").asLong()));
                JsonNode cells = manifest.path("cells");
                assertEquals(1, cells.size());
                ObjectNode patch = (ObjectNode) cells.get(0);
                assertEquals(sheet, patch.path("sheetId").asText());
                assertEquals(10, patch.path("row").asInt(-1));
                assertEquals(7, patch.path("column").asInt(-1));
                assertTrue(patch.path("value").isNumber());
                assertEquals(15, patch.path("value").intValue());
                ObjectNode readback = patch.deepCopy();
                readback.remove("before");
                readback.put("formula", "");
                ObjectNode receipt = obj().put("transportVersion", 2).put("ok", true)
                    .put("callId", manifest.path("callId").asText()).put("claimToken", manifest.path("claimToken").asText())
                    .put("argsHash", manifest.path("argsHash").asText()).put("fencingToken", manifest.path("fencingToken").asLong());
                receipt.set("cells", arr().add(readback));
                runs.receiptControlled(id, 1, receipt);
                waitFor(runs, id, r -> "COMPLETED".equals(r.path("status").asText()));
                reportState(fixture, id, "completed", start);

                JsonNode reloaded = parse(String.valueOf(fixture.status(book).get("content")));
                JsonNode written = cell(reloaded, sheet, 10, 7);
                assertTrue(written.path("v").isNumber());
                assertEquals(15, written.path("v").intValue());
                assertEquals(2, written.path("t").asInt());
                original.set("v", written.path("v"));
                original.put("t", 2);
                assertTrue("The server copy changed outside H11", before.equals(reloaded));

                long eventStart = System.nanoTime();
                List<JsonNode> events = runs.events(id, 1, 0);
                assertTrue(events.stream().anyMatch(e -> "PLAN_READY".equals(e.path("type").asText())));
                assertTrue(events.stream().anyMatch(e -> "CONTROLLED_SAVED".equals(e.path("type").asText())));
                assertEquals("COMPLETED", events.get(events.size() - 1).path("type").asText());
                assertTrue(runs.events(id, 1, events.get(events.size() - 1).path("sequence").asLong()).isEmpty());
                System.out.printf("large-workbook events=%d elapsed-ms=%d%n", events.size(),
                    (System.nanoTime() - eventStart) / 1_000_000);
                try {
                    runs.events(id, 2, 0);
                    fail("Other users must not read the run ledger");
                } catch (IllegalArgumentException expected) {
                    assertEquals("任务不存在或无权访问", expected.getMessage());
                }
            } finally {
                fixture.runs.destroy();
            }
        }
    }

    private static JsonNode cell(JsonNode snapshot, String sheet, int row, int column) {
        return snapshot.path("sheets").path(sheet).path("cellData")
            .path(String.valueOf(row)).path(String.valueOf(column));
    }

    private static ArrayNode workbookScopes(JsonNode snapshot) {
        ArrayNode scopes = arr();
        for (JsonNode sheet : snapshot.path("sheets")) {
            int columns = sheet.path("columnCount").asInt();
            StringBuilder last = new StringBuilder();
            for (int n = columns; n > 0; n = (n - 1) / 26) last.insert(0, (char) ('A' + (n - 1) % 26));
            scopes.add(obj().put("sheetId", sheet.path("id").asText())
                .put("range", "A1:" + last + sheet.path("rowCount").asInt()));
        }
        return scopes;
    }

    private static String response(String sheet) {
        String example = AgentPlan.scalarQueryFewShot();
        ObjectNode plan = (ObjectNode) parse(example.substring(example.indexOf('{'), example.lastIndexOf('}') + 1));
        plan.put("goal", GOAL);
        JsonNode steps = plan.path("steps");
        addQueryBindings((ObjectNode) steps.get(0).path("inputBindings"), sheet, PRESSURE);
        addQueryBindings((ObjectNode) steps.get(2).path("inputBindings"), sheet, CALL);
        ((ObjectNode) steps.get(1).path("inputBindings")).put("select", "hits.0.values.E");
        ((ObjectNode) steps.get(3).path("inputBindings")).put("select", "hits.0.values.E");
        ((ObjectNode) steps.get(5).path("inputBindings").path("actions").get(0).path("target")).put("sheetId", sheet);
        ((ObjectNode) steps.get(6).path("inputBindings")).put("sheetId", sheet);
        return plan.toString();
    }

    private static void addQueryBindings(ObjectNode args, String sheet, String label) {
        args.set("sheetIds", arr().add(sheet));
        ObjectNode where = (ObjectNode) args.path("where");
        where.set("column", obj().put("letter", "D"));
        where.set("values", arr().add(label));
        args.set("returnColumns", arr().add(obj().put("letter", "E")));
    }

    private static ObjectNode waitFor(AgentRunService runs, String id, Predicate<JsonNode> condition) throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            runs.scheduleRun(id, 1);
            ObjectNode run = runs.get(id, 1);
            if (condition.test(run)) return run;
            String status = run.path("status").asText();
            if (java.util.Arrays.asList("FAILED", "PAUSED", "WAITING_USER", "CANCELLED").contains(status)) {
                fail(status + " " + run.path("message").asText() + " " + run.path("question").asText());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Run " + id + " never reached the expected state");
    }

    private static void reportState(A1TestFixture fixture, String id, String stage, long start) {
        long bytes = fixture.db.queryForObject("select octet_length(state_json) from ai_agent_run where run_id=?",
            Long.class, id);
        System.out.printf("large-workbook run=%s stage=%s state-bytes=%d elapsed-ms=%d%n", id, stage, bytes,
            (System.nanoTime() - start) / 1_000_000);
    }
}
