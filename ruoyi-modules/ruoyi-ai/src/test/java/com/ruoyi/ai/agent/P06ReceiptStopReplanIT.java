package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * P06：回执丢失/重复回执、停止、重规划保护（隔离 MySQL A1 库）。
 *
 * 只在显式配置 a1.mysql.url 时执行；缺失时逐条打印 SKIP 并返回（不伪造通过）。
 * 复用 A1TestFixture + ControlledWriteService 的真实 claim/receipt 与 run 状态机。
 */
public class P06ReceiptStopReplanIT extends TestCase {
    private A1TestFixture f;
    private ControlledWriteService service;

    protected void setUp() throws Exception {
        String url = System.getProperty("a1.mysql.url", "");
        if (url == null || url.trim().isEmpty()) {
            System.out.println("SKIP P06ReceiptStopReplanIT: a1.mysql.url not set (isolated DB required)");
            return;
        }
        assertTrue("P06 requires prepared A1 schema", Boolean.getBoolean("a1.schema.prepared"));
        f = new A1TestFixture();
        service = new ControlledWriteService(new AgentStore(f.db), f.guard, f.workbooks, f.versions, f.tx.getTransactionManager());
        A1TestFixture.inject(service, "enabled", true);
        A1TestFixture.inject(f.runs, "controlled", service);
        A1TestFixture.inject(f.guard, "enabled", true);
        A1TestFixture.inject(f.runs, "replanning", true);
        A1TestFixture.inject(f.runs, "tokenLimit", 60000);
        A1TestFixture.inject(f.runs, "timeoutMs", 900000L);
    }

    private boolean ready(String test) {
        if (f == null) {
            System.out.println("SKIP " + test + ": a1.mysql.url not set");
            return false;
        }
        return true;
    }

    private long seedWorkbook() {
        return f.seed("{\"id\":\"p06\",\"sheetOrder\":[\"s\"],\"sheets\":{\"s\":{\"id\":\"s\",\"name\":\"Orders\","
            + "\"rowCount\":20,\"columnCount\":10,\"cellData\":{\"0\":{\"0\":{\"v\":\"keep\",\"t\":1}}}}}}");
    }

    private ObjectNode writeRequest(long workbook) {
        ObjectNode ws = f.runs.workspace(workbook, 1);
        ObjectNode request = obj().put("requestId", UUID.randomUUID().toString())
            .put("workbookId", workbook)
            .put("branchId", ws.path("branchId").asLong())
            .put("loadedRevision", ws.path("loadedRevision").asText())
            .put("expectedRevision", ws.path("revision").asText())
            .put("expectedDraftVersion", -1)
            .put("expectedBranchVersion", 0)
            .put("activeSheetId", "s")
            .put("overwrite", "empty-only")
            .put("goal", "write");
        request.set("writeScopes", parse("[{\"sheetId\":\"s\",\"range\":\"B2:C3\"}]"));
        request.set("actions", parse("[{\"type\":\"setCell\",\"sheetId\":\"s\",\"range\":\"B2\",\"value\":11}]"));
        return request;
    }

    private ObjectNode claim(ObjectNode run) {
        return service.claim(run.path("runId").asText(), 1,
            obj().put("clientId", "p06").put("fencingToken", run.path("fencingToken").asLong()));
    }

    private ObjectNode receipt(ObjectNode manifest) {
        ObjectNode q = obj().put("transportVersion", 2).put("callId", manifest.path("callId").asText())
            .put("claimToken", manifest.path("claimToken").asText()).put("argsHash", manifest.path("argsHash").asText())
            .put("fencingToken", manifest.path("fencingToken").asLong()).put("ok", true);
        ArrayNode cells = arr();
        for (com.fasterxml.jackson.databind.JsonNode cell : manifest.path("cells")) {
            ObjectNode value = cell.deepCopy();
            value.remove("before");
            value.put("formula", "");
            cells.add(value);
        }
        q.set("cells", cells);
        return q;
    }

    private void mutate(ObjectNode run, Consumer<ObjectNode> fn) {
        f.tx.execute(tx -> {
            AgentStore store = new AgentStore(f.db);
            ObjectNode state = store.locked(run.path("runId").asText());
            fn.accept(state);
            store.save(state);
            return null;
        });
    }

    private void scanUntil(ObjectNode run, String status) {
        int pages = f.db.queryForObject("select count(*) from ai_agent_run", Integer.class) / 20 + 3;
        for (int i = 0; i < pages; i++) {
            f.runs.tick();
            if (status.equals(f.runs.get(run.path("runId").asText(), 1).path("status").asText())) return;
        }
        fail("scheduler did not reconcile to " + status);
    }

    private void reject(Runnable action) {
        try {
            action.run();
            fail("unsafe action accepted");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    // ---------------------------------------------------------------- P06-a

    /** 同一 callId+claimToken+argsHash 的 receipt 重复提交：返回已记录事实，不产生第二次写入。 */
    public void testP06aDuplicateReceiptDoesNotWriteTwice() {
        if (!ready("P06-a duplicate receipt")) return;
        long workbook = seedWorkbook();
        ObjectNode run = service.create(writeRequest(workbook), 1);
        ObjectNode manifest = claim(run);
        ObjectNode request = receipt(manifest);

        ObjectNode first = service.receipt(run.path("runId").asText(), 1, request);
        assertEquals("COMPLETED", first.path("status").asText());
        assertEquals("SAVED", first.path("persistenceStatus").asText());
        Map<String, Object> saved = f.status(workbook);
        Object contentAfterFirst = saved.get("content");
        long draftVersionAfterFirst = ((Number) ((Map<?, ?>) saved.get("workingState")).get("version")).longValue();
        assertTrue(String.valueOf(contentAfterFirst).contains("\"v\":11"));

        ObjectNode second = service.receipt(run.path("runId").asText(), 1, request);
        assertEquals("重复回执必须返回已记录事实", "COMPLETED", second.path("status").asText());
        assertEquals("重复回执不得改变草稿版本", draftVersionAfterFirst,
            ((Number) ((Map<?, ?>) f.status(workbook).get("workingState")).get("version")).longValue());
        assertEquals("重复回执不得产生第二次内容变更", contentAfterFirst, f.status(workbook).get("content"));
        assertEquals("调用账本只允许一次", 1,
            f.db.queryForObject("select count(*) from ai_agent_tool_call where run_id=?", Integer.class,
                run.path("runId").asText()).intValue());
    }

    // ---------------------------------------------------------------- P06-b

    /** CLAIMED 后 receipt 缺失/超时：进入 UNKNOWN/待核实，不得 COMPLETED，不得自动重派写。 */
    public void testP06bMissingReceiptBecomesUnknownNotCompleted() throws Exception {
        if (!ready("P06-b missing receipt")) return;
        long workbook = seedWorkbook();
        ObjectNode run = service.create(writeRequest(workbook), 1);
        ObjectNode manifest = claim(run);
        mutate(run, state -> state.put("deadline", 1));
        A1TestFixture.inject(f.guard, "enabled", false);
        try {
            scanUntil(run, "PAUSED");
            ObjectNode paused = f.runs.get(run.path("runId").asText(), 1);
            assertFalse("CLAIMED 不得被当作已完成", "CLAIMED".equals(paused.path("call").path("status").asText()));
            assertEquals("UNKNOWN", paused.path("call").path("status").asText());
            assertFalse("COMPLETED".equals(paused.path("status").asText()));
            assertNull("缺失回执不得写工作草稿", f.status(workbook).get("workingState"));
            reject(() -> service.receipt(run.path("runId").asText(), 1, receipt(manifest)));
        } finally {
            A1TestFixture.inject(f.guard, "enabled", true);
        }
    }

    // ---------------------------------------------------------------- P06-c

    /** 计划执行中 cancel：CANCELLED、无完成文案、无目标写入、草稿不变、已完成步骤保留。 */
    public void testP06cCancelStopsWithoutWriteAndKeepsCompletedSteps() {
        if (!ready("P06-c cancel")) return;
        long workbook = seedWorkbook();
        ObjectNode run = service.create(writeRequest(workbook), 1);
        ObjectNode manifest = claim(run);
        mutate(run, state -> state.set("completedSteps", arr().add(
            obj().put("stepId", "R1").put("tool", "read_range").put("status", "SUCCEEDED"))));

        f.runs.cancel(run.path("runId").asText(), 1);
        reject(() -> service.receipt(run.path("runId").asText(), 1, receipt(manifest)));

        ObjectNode workspace = f.runs.workspace(workbook, 1);
        ObjectNode ended = f.runs.resume(run.path("runId").asText(), 1,
            obj().put("reloadedServerDraft", true).put("expectedRevision", workspace.path("revision").asText()));
        assertEquals("CANCELLED", ended.path("status").asText());
        assertFalse("取消不得产生完成成功文案", ended.path("status").asText().contains("COMPLETED"));
        assertNull("取消不得写工作草稿", f.status(workbook).get("workingState"));
        assertEquals("已成功前序步骤不得被回滚", 1, ended.path("completedSteps").size());
        assertEquals("R1", ended.path("completedSteps").get(0).path("stepId").asText());
    }

    // ---------------------------------------------------------------- P06-d

    /** 已成功写入后某步失败/重规划：保持保护、不产生新计划、不第二次写。 */
    public void testP06dReplanAfterCompletedWriteIsBlockedWithoutSecondWrite() {
        if (!ready("P06-d replan")) return;
        long workbook = seedWorkbook();
        long branch = f.request(workbook, -1, null, "{}").getBranchId();
        String runId = UUID.randomUUID().toString();
        ObjectNode state = obj().put("runId", runId).put("userId", 1).put("workbookId", workbook)
            .put("branchId", branch).put("revision", hash(obj())).put("status", "WAITING_USER")
            .put("version", 0).put("eventSeq", 0).put("fencingToken", 1)
            .put("deadline", System.currentTimeMillis() + 600000).put("planVersion", 1);
        state.set("constraints", arr());
        ObjectNode completed = obj().put("stepId", "W").put("tool", "apply_actions").put("status", "SUCCEEDED");
        state.set("completedSteps", arr().add(completed));
        state.set("outputs", obj().put("keep", "evidence"));
        state.set("plan", obj().set("steps", arr().add(completed)));
        f.db.update("insert into ai_agent_run values(?,?,?,?,?,?,'WAITING_USER',?,0,now(3),now(3))",
            runId, 1, workbook, branch, UUID.randomUUID().toString(), hash(state), state.toString());
        f.db.update("insert into ai_agent_lease values(?,?,1,?)", workbook, runId, System.currentTimeMillis() + 600000);
        ObjectNode call = obj().put("callId", "history").put("tool", "apply_actions").put("status", "SUCCEEDED");
        f.db.update("insert into ai_agent_tool_call values(?,?,?,?,?)", runId, "history", "SUCCEEDED", hash(call), call.toString());

        ObjectNode after = f.runs.answer(runId, 1, obj().put("answer", "continue remaining work"));
        assertEquals("已完成写入后重规划必须保持保护", "PAUSED", after.path("status").asText());
        assertEquals("不得推进计划版本", 1, after.path("planVersion").asInt());
        assertNull("不得产生第二次写入", f.status(workbook).get("workingState"));
        assertEquals("保留已有输出证据", "evidence", after.path("outputs").path("keep").asText());
        assertEquals("调用账本不得新增写调用", 1,
            f.db.queryForObject("select count(*) from ai_agent_tool_call where run_id=?", Integer.class, runId).intValue());
    }
}
