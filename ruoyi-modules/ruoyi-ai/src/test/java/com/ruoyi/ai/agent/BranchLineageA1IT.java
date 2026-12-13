package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.domain.dto.WorkingStateRequest;
import com.ruoyi.common.core.domain.R;
import junit.framework.TestCase;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * Phase 1 血缘保护 A1 隔离反例（直接 INSERT，不经过产品初始化）。
 * 缺 a1.mysql.url 时 SKIP，不伪造通过；只连 33357/a1_isolated。
 */
public class BranchLineageA1IT extends TestCase {
    private A1TestFixture f;
    private long w;
    private long branch;

    protected void setUp() throws Exception {
        if (System.getProperty("a1.mysql.url", "").trim().isEmpty()) {
            System.out.println("SKIP BranchLineageA1IT: a1.mysql.url not set");
            return;
        }
        f = new A1TestFixture();
        f.identity();
        A1TestFixture.inject(f.guard, "enabled", true);
        w = f.seed("{}");
        branch = f.db.queryForObject("select current_branch_id from ai_workbook where workbook_id=?", Long.class, w);
    }

    private boolean ready(String test) {
        if (f == null) {
            System.out.println("SKIP " + test + ": a1.mysql.url not set");
            return false;
        }
        return true;
    }

    private String insertCommit(int commitNo, long commitWorkbook, long commitBranch, String created, String message) {
        String id = UUID.randomUUID().toString();
        f.db.update("insert into ai_workbook_commit(commit_id,workbook_id,branch_id,parent_commit_id,second_parent_id,"
                + "commit_no,commit_message,source,author_user_id,author_name,operation_id,action_schema_version,"
                + "planned_actions_json,executed_changes_json,inverse_changes_json,diff_summary_json,knowledge_refs_json,"
                + "data_context_json,execution_context_json,before_hash,after_hash,validation_json,snapshot_id,created_time) "
                + "values(?,?,?,null,null,?,?,'test',1,'tester',?,'2.0','[]','[]','[]','{}','[]','{}','{}',?,?,'{}',?,?)",
            id, commitWorkbook, commitBranch, commitNo, message, UUID.randomUUID().toString(),
            hash(obj()), hash(obj()), UUID.randomUUID().toString(), created);
        return id;
    }

    private void setHead(String commitId, String branchCreated) {
        f.db.update("update ai_workbook_branch set head_commit_id=?,created_time=?,update_time=now(3) where branch_id=?",
            commitId, branchCreated, branch);
        f.db.update("update ai_workbook set current_branch_id=null,version=0 where workbook_id=?", w);
    }

    private void resetBranch() {
        f.db.update("update ai_workbook_branch set head_commit_id=null where branch_id=?", branch);
        f.db.update("delete from ai_workbook_snapshot where workbook_id=?", w);
        f.db.update("delete from ai_workbook_commit where workbook_id=?", w);
    }

    private void setHeadNow(String commitId) {
        f.db.update("update ai_workbook_branch set head_commit_id=?,created_time=now(3),update_time=now(3) where branch_id=?",
            commitId, branch);
        f.db.update("update ai_workbook set current_branch_id=null,version=0 where workbook_id=?", w);
    }

    private void caseAOldBranch() {
        resetBranch();
        String old = insertCommit(1, w, branch, "2026-11-09 00:00:00", "初始化工作簿");
        setHead(old, "2026-11-09 00:00:00");
    }

    private void caseSixtySecondOld() {
        resetBranch();
        String old = insertCommit(1, w, branch, "2026-12-08 00:00:00", "初始化工作簿");
        f.db.update("update ai_workbook_commit set created_time=date_sub(now(3), interval 60 second) where commit_id=?", old);
        setHead(old, "2026-12-08 00:00:00");
        f.db.update("update ai_workbook_branch set created_time=date_sub(now(3), interval 60 second) where branch_id=?", branch);
    }

    private void caseContentMismatch() {
        resetBranch();
        String init = insertCommit(1, w, branch, "2026-12-08 23:00:00", "初始化工作簿");
        f.db.update("update ai_workbook_commit set created_time=now(3) where commit_id=?", init);
        long created = f.workbooks.selectById(w, 1L).getCreateTime().getTime();
        f.db.update("update ai_workbook_commit set operation_id=?,after_hash=? where commit_id=?",
            "init:" + w + ":" + created, hash(parse("{\"different\":true}")), init);
        setHeadNow(init);
    }

    private void caseBOtherWorkbookHead() {
        resetBranch();
        String other = insertCommit(1, w + 999, branch, "2026-12-08 00:00:00", "初始化工作簿");
        setHead(other, "2026-12-08 00:00:00");
    }

    private void caseCHeadMissing() {
        resetBranch();
        setHead(null, "2026-12-08 00:00:00");
    }

    private void caseDInitOldHeadNew() {
        resetBranch();
        insertCommit(1, w, branch, "2026-11-09 00:00:00", "初始化工作簿");
        String head = insertCommit(2, w, branch, "2026-12-08 23:00:00", "新提交");
        f.db.update("update ai_workbook_commit set created_time=now(3) where commit_id=?", head);
        setHeadNow(head);
    }

    private String caseENormal() {
        resetBranch();
        String init = insertCommit(1, w, branch, "2026-12-08 23:00:00", "初始化工作簿");
        f.db.update("update ai_workbook_commit set created_time=now(3) where commit_id=?", init);
        // A3：new-code init marker + A1 content binding.
        long created = f.workbooks.selectById(w, 1L).getCreateTime().getTime();
        f.db.update("update ai_workbook_commit set operation_id=?,after_hash=? where commit_id=?",
            "init:" + w + ":" + created, hash(parse("{}")), init);
        setHeadNow(init);
        return init;
    }

    private ObjectNode createRequest() {
        return obj().put("requestId", UUID.randomUUID().toString()).put("workbookId", w)
            .put("branchId", branch).put("goal", "lineage probe")
            .put("expectedRevision", hash(parse("{}")));
    }

    private void assertRejected(String label) throws Exception {
        assertEquals(label + " fixture row", 1,
            f.db.queryForObject("select count(*) from ai_workbook where workbook_id=? and user_id=1", Integer.class, w).intValue());
        assertNotNull(label + " mapper row", f.workbooks.selectById(w, 1L));
        try {
            f.runs.readOnlySnapshot(w, 1L);
            fail(label + " readOnlySnapshot 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
        try {
            f.runs.workspace(w, 1L);
            fail(label + " workspace 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
        try {
            f.runs.create(createRequest(), 1L);
            fail(label + " create 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }

        WorkingStateRequest save = new WorkingStateRequest();
        save.setBranchId(branch);
        save.setBaseVersion(0L);
        save.setBaseCommitId(null);
        save.setExpectedDraftVersion(-1L);
        save.setLoadedRevision(hash(parse("{}")));
        save.setContent("{}");
        save.setPlannedActions(new ArrayList<>());
        save.setExecutedChanges(new ArrayList<>());
        R<Map<String, Object>> saved = f.service.saveWorkingState(w, save);
        assertEquals(409, saved.getCode());
        assertEquals(BranchLineage.MISMATCH, saved.getMsg());

        BatchWriteService batch = new BatchWriteService(new AgentStore(f.db), f.guard, f.workbooks, f.versions,
            f.tx.getTransactionManager());
        try {
            batch.listPlans(w, branch, 1L, 1, 10);
            fail(label + " C2 listPlans 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
        try {
            Method current = BatchWriteService.class.getDeclaredMethod("current", ObjectNode.class);
            current.setAccessible(true);
            current.invoke(batch, obj().put("workbookId", w).put("branchId", branch).put("userId", 1L));
            fail(label + " C2 current 未拒绝");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            assertTrue(expected.getCause() instanceof IllegalArgumentException);
            assertEquals(BranchLineage.MISMATCH, expected.getCause().getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        ControlledWriteService controlled = new ControlledWriteService(new AgentStore(f.db), f.guard,
            f.workbooks, f.versions, f.tx.getTransactionManager());
        inject(controlled, "enabled", true);
        inject(controlled, "b8EffectEnabled", true);
        inject(controlled, "b9ResultEnabled", true);
        try {
            controlled.resultArtifacts(w, 1L);
            fail(label + " B9 resultArtifacts 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
        try {
            controlled.readOnlyResults(w, 1L);
            fail(label + " C4-A readOnlyResults 未拒绝");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
    }

    private void inject(Object target, String field, Object value) throws Exception {
        java.lang.reflect.Field declared = target.getClass().getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(target, value);
    }

    /** P1-2：C2 历史结果入口（registerPlan 重放 / resolve* / getPlan / continuePlan / cancelPlan / view / create）血缘门禁。 */
    private BatchWriteService batchService() throws Exception {
        BatchWriteService batch = new BatchWriteService(new AgentStore(f.db), f.guard, f.workbooks, f.versions,
            f.tx.getTransactionManager());
        inject(batch, "agentEnabled", true);
        inject(batch, "controlledEnabled", true);
        inject(batch, "enabled", true);
        return batch;
    }

    /**
     * 本用例的绿路径会调用 planCreated/created → progressView，需要 C2 效果/批次/检查点三张表；
     * A1TestFixture 的 prepared 模式只校验核心表。这里按 BatchWriteServiceMysqlTest.setUp 的写法
     * 幂等执行 C2 增量 SQL（全部 CREATE TABLE IF NOT EXISTS，无 DROP），使本用例自包含。
     */
    private void ensureBatchLedgerSchema() throws Exception {
        String module = System.getProperty("a1.module", System.getProperty("basedir", "."));
        for (String file : new String[]{"ai_agent_controlled_write_v2.sql", "ai_agent_batch_write_v2.sql"}) {
            String sql = new String(Files.readAllBytes(Paths.get(module, "sql", file)), StandardCharsets.UTF_8);
            for (String statement : sql.replaceAll("(?m)^--[^\\r\\n]*", "").trim().split(";")) {
                String trimmed = statement.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    f.db.execute(trimmed);
                } catch (org.springframework.dao.DataAccessException alreadyMigrated) {
                    if (!String.valueOf(alreadyMigrated.getMessage()).contains("Duplicate")) throw alreadyMigrated;
                }
            }
        }
    }

    private ObjectNode planRequest() {
        ObjectNode request = obj().put("transportVersion", 2).put("requestId", UUID.randomUUID().toString())
            .put("workbookId", w).put("branchId", branch)
            .put("expectedDraftVersion", -1L).put("expectedBranchVersion", 0L)
            .put("loadedRevision", hash(parse("{}"))).put("overwrite", "empty-only");
        request.set("sheets", arr().add(obj().put("sheetId", "s").put("startRow", 0).put("startColumn", 0)
            .set("values", arr().add(arr().add(1)))));
        return request;
    }

    private ObjectNode batchCreateRequest() {
        return obj().put("transportVersion", 2).put("requestId", UUID.randomUUID().toString())
            .put("workbookId", w).put("branchId", branch).put("activeSheetId", "s")
            .put("overwrite", "empty-only");
    }

    private void insertRun(ObjectNode state) {
        assertEquals("直接 INSERT 历史 run 必须成功", 1, f.db.update("insert into ai_agent_run"
                + "(run_id,user_id,workbook_id,branch_id,request_id,request_hash,status,state_json,row_version,created_at,updated_at) "
                + "values(?,1,?,?,?,?,?,?,0,now(3),now(3))",
            text(state, "runId"), w, branch, text(state, "requestId"), text(state, "requestHash"),
            text(state, "status"), state.toString()));
    }

    /** A1 夹具风格：不经过产品初始化，直接造 plan anchor + 无 batchPlanId 的 batch run 两条历史（含一条批次账本行）。 */
    private String seedHistoricalRuns(String planId, ObjectNode planRequest, String batchRunId, ObjectNode createRequest) {
        ObjectNode planState = obj();
        planState.put("version", 1).put("status", "ACTIVE").put("overwrite", "empty-only").put("totalBatches", 0);
        planState.set("runs", arr());
        planState.set("targets", arr());
        planState.set("scopes", arr());
        ObjectNode plan = obj();
        plan.put("runId", planId).put("kind", "BATCH_WRITE").put("userId", 1L)
            .put("workbookId", w).put("branchId", branch)
            .put("requestId", text(planRequest, "requestId")).put("requestHash", WriteManifest.digest(planRequest))
            .put("status", "EXECUTING").put("version", 0).put("eventSeq", 0)
            .put("effectId", UUID.randomUUID().toString())
            .put("expectedDraftVersion", -1L).put("loadedRevision", hash(parse("{}")))
            .put("totalBatches", 0).put("batchPlanId", planId);
        plan.set("batchPlan", planState);
        insertRun(plan);

        String batchEffectId = UUID.randomUUID().toString();
        ObjectNode batch = obj();
        batch.put("runId", batchRunId).put("kind", "BATCH_WRITE").put("userId", 1L)
            .put("workbookId", w).put("branchId", branch)
            .put("requestId", text(createRequest, "requestId")).put("requestHash", WriteManifest.digest(createRequest))
            .put("status", "EXECUTING").put("version", 0).put("eventSeq", 0)
            .put("effectId", batchEffectId)
            .put("expectedDraftVersion", -1L).put("loadedRevision", hash(parse("{}")))
            .put("totalBatches", 1);
        insertRun(batch);
        // batch.view 通过 ai_agent_write_batch 反查 run（runOf），因此历史夹具必须带一条真实批次账本行。
        assertEquals("直接 INSERT 历史批次账本行必须成功", 1, f.db.update("insert into ai_agent_write_batch"
                + "(run_id,effect_id,batch_index,batch_id,status,chunk_ref,chunk_rows,row_start,verification_spec_id,"
                + "params_hash,manifest_json,expected_before,expected_after,created_at,updated_at) "
                + "values(?,?,0,?,'PLANNED',?,0,0,?,?,?,?,?,now(3),now(3))",
            batchRunId, batchEffectId, UUID.randomUUID().toString(), "hist#0",
            hash(obj()), hash(obj()), "{}", hash(obj()), hash(obj())));
        return batchEffectId;
    }

    private void assertLineageRejected(String label, Runnable call) {
        try {
            call.run();
            fail(label + " 未拒绝：历史结果入口绕过了 BranchLineage 硬校验");
        } catch (IllegalArgumentException expected) {
            assertEquals(label + " 必须返回统一血缘错误", BranchLineage.MISMATCH, expected.getMessage());
        }
    }

    /** 一次运行收集全部入口的绕过证据（先红后绿时能看到每一条入口的真实行为）。 */
    private void assertAllLineageRejected(Map<String, Runnable> entries) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Runnable> entry : entries.entrySet()) {
            try {
                entry.getValue().run();
                problems.add(entry.getKey() + "=返回了历史结果（未拒绝）");
            } catch (IllegalArgumentException expected) {
                if (!BranchLineage.MISMATCH.equals(expected.getMessage())) problems.add(entry.getKey() + "=拒绝原因不是血缘错误:" + expected.getMessage());
            } catch (RuntimeException unexpected) {
                problems.add(entry.getKey() + "=意外异常:" + unexpected);
            }
        }
        assertTrue("历史结果入口必须全部先过 BranchLineage 血缘门，实际: " + problems, problems.isEmpty());
    }

    public void testHistoricalResultEntriesRequireLineageGate() throws Exception {
        if (!ready("BranchLineageA1IT P1-2 historical entries")) return;
        ensureBatchLedgerSchema();
        BatchWriteService batch = batchService();
        String planId = UUID.randomUUID().toString();
        String batchRunId = UUID.randomUUID().toString();
        ObjectNode planRequest = planRequest();
        ObjectNode createRequest = batchCreateRequest();
        String batchEffectId = seedHistoricalRuns(planId, planRequest, batchRunId, createRequest);
        String planRequestId = text(planRequest, "requestId");
        ObjectNode resolvePlan = obj().put("transportVersion", 2).put("requestId", planRequestId)
            .put("workbookId", w).put("branchId", branch)
            .put("requestDigest", WriteManifest.digest(planRequest));
        ObjectNode resolveBatch = obj().put("transportVersion", 2);
        resolveBatch.set("request", createRequest);
        ObjectNode forward = obj().put("transportVersion", 2).put("expectedDraftVersion", -1L)
            .put("expectedBranchVersion", 0L).put("loadedRevision", hash(parse("{}")));
        ObjectNode cancel = obj().put("transportVersion", 2);

        // 1) 正常血缘（指针 null，A3+A1 可证明）：历史重放/历史结果必须仍然成功。
        caseENormal();
        assertEquals("正常血缘下 registerPlan 重放必须返回同一计划", planId,
            text(batch.registerPlan(planRequest, 1).path("plan"), "planId"));
        assertTrue("正常血缘下 resolvePlanCreation 必须 creationVerified=true",
            batch.resolvePlanCreation(resolvePlan, 1).path("creationVerified").asBoolean());
        assertTrue("正常血缘下 resolveBatchCreation 必须 creationVerified=true",
            batch.resolveBatchCreation(resolveBatch, 1).path("creationVerified").asBoolean());
        assertEquals("正常血缘下 getPlan 必须正常返回", planId, text(batch.getPlan(planId, 1), "planId"));
        assertEquals("正常血缘下 view 必须返回历史批次账本", batchRunId, text(batch.view(batchEffectId, 1), "runId"));
        assertEquals("正常血缘下 createFromHttp 幂等重放必须返回同一 runId", batchRunId,
            text(batch.createFromHttp(createRequest, 1).path("creation"), "runId"));

        // 2) initializeWorkbook 修复指针后（非空）：非空路径语义不变，历史重放仍成功。
        f.service.initializeWorkbook(f.workbooks.selectById(w, 1L), 1L, "tester");
        assertEquals("前置：initializeWorkbook 必须把指针修复为非空", branch,
            f.workbooks.selectById(w, 1L).getCurrentBranchId().longValue());
        assertEquals("非空指针下 registerPlan 重放必须返回同一计划", planId,
            text(batch.registerPlan(planRequest, 1).path("plan"), "planId"));
        assertTrue("非空指针下 resolvePlanCreation 必须 creationVerified=true",
            batch.resolvePlanCreation(resolvePlan, 1).path("creationVerified").asBoolean());

        // 3) 破坏血缘（旧 operation_id + head 旧 + 指针 null）：所有历史结果入口必须先过血缘门。
        caseAOldBranch();
        int runsBefore = f.db.queryForObject("select count(*) from ai_agent_run where workbook_id=?", Integer.class, w);
        Map<String, Runnable> entries = new LinkedHashMap<>();
        entries.put("registerPlan 历史重放", () -> batch.registerPlan(planRequest, 1));
        entries.put("resolvePlanCreation", () -> batch.resolvePlanCreation(resolvePlan, 1));
        entries.put("resolveBatchCreation", () -> batch.resolveBatchCreation(resolveBatch, 1));
        entries.put("getPlan", () -> batch.getPlan(planId, 1));
        entries.put("continuePlan", () -> batch.continuePlan(planId, 1, forward, 1));
        entries.put("cancelPlan", () -> batch.cancelPlan(planId, 1, cancel));
        entries.put("view", () -> batch.view(batchEffectId, 1));
        entries.put("createFromHttp 幂等重放", () -> batch.createFromHttp(createRequest, 1));
        assertAllLineageRejected(entries);
        assertEquals("拒绝历史结果前后 ai_agent_run 行数必须不变（不得产生新历史）", runsBefore,
            f.db.queryForObject("select count(*) from ai_agent_run where workbook_id=?", Integer.class, w).intValue());

        // 4) 旧 init 标记 + 指针非空：仅 audit，不拒绝（Phase 1 非空路径语义保持不变）。
        f.db.update("update ai_workbook set current_branch_id=? where workbook_id=?", branch, w);
        assertEquals("非空指针（旧 init 标记）下 registerPlan 重放仍须返回同一计划", planId,
            text(batch.registerPlan(planRequest, 1).path("plan"), "planId"));
        assertTrue("非空指针（旧 init 标记）下 resolvePlanCreation 仍 creationVerified=true（仅 audit）",
            batch.resolvePlanCreation(resolvePlan, 1).path("creationVerified").asBoolean());
        assertEquals("非空指针（旧 init 标记）下 view 仍返回历史批次账本（仅 audit）", batchRunId,
            text(batch.view(batchEffectId, 1), "runId"));
        assertEquals("非空指针（旧 init 标记）下 createFromHttp 重放仍成功（仅 audit）", batchRunId,
            text(batch.createFromHttp(createRequest, 1).path("creation"), "runId"));

        // 5) 指针回退 null：同一历史必须重新被拒绝，证明第 4 步的放行只是非空语义而非全局降级。
        f.db.update("update ai_workbook set current_branch_id=null where workbook_id=?", w);
        assertLineageRejected("registerPlan 指针回退 null", () -> batch.registerPlan(planRequest, 1));
    }

    public void testNewWorkbookUsesDbCreateTimeAndDeterministicInitMarker() throws Exception {
        if (!ready("BranchLineageA1IT A2/A3 creation")) return;
        com.ruoyi.ai.service.impl.AiWorkbookServiceImpl workbooks = new com.ruoyi.ai.service.impl.AiWorkbookServiceImpl();
        inject(workbooks, "workbookMapper", f.workbooks);
        inject(workbooks, "versionService", f.service);
        inject(workbooks, "agentWriteGuard", f.guard);
        com.ruoyi.ai.domain.AiWorkbook request = new com.ruoyi.ai.domain.AiWorkbook();
        request.setName("a2-a3-" + UUID.randomUUID());
        request.setType("created");
        request.setContent("{}");
        R<com.ruoyi.ai.domain.AiWorkbook> saved = workbooks.save(request);
        assertEquals(saved.getMsg(), 200, saved.getCode());
        com.ruoyi.ai.domain.AiWorkbook created = f.workbooks.selectById(saved.getData().getWorkbookId(), 1L);
        assertNotNull("create_time 必须回读 DB 值", created.getCreateTime());
        long branch = f.db.queryForObject("select current_branch_id from ai_workbook where workbook_id=?", Long.class, created.getWorkbookId());
        Map<String, Object> init = f.versions.selectInitCommit(created.getWorkbookId(), branch);
        assertNotNull("init commit 必须存在", init);
        assertEquals("init:" + created.getWorkbookId() + ":" + created.getCreateTime().getTime(),
            String.valueOf(init.get("operationId")));
        assertEquals(created.getContentHash(), String.valueOf(init.get("afterHash")));
    }

    public void testCounterexamplesAndNormalControl() throws Exception {
        if (!ready("BranchLineageA1IT")) return;
        int runBefore = f.db.queryForObject("select count(*) from ai_agent_run where workbook_id=?", Integer.class, w);
        int stateBefore = f.db.queryForObject("select count(*) from ai_workbook_working_state where workbook_id=?", Integer.class, w);

        caseAOldBranch();
        assertRejected("A 旧 main");
        caseSixtySecondOld();
        assertRejected("A2 60 秒旧历史");
        caseBOtherWorkbookHead();
        assertRejected("B 其他 workbook head");
        caseCHeadMissing();
        assertRejected("C head 为空");
        caseDInitOldHeadNew();
        assertRejected("D init 旧 head 新");
        caseContentMismatch();
        assertRejected("A1 内容不符");

        String normalHead = caseENormal();
        f.service.initializeWorkbook(f.workbooks.selectById(w, 1L), 1L, "tester");
        com.ruoyi.ai.domain.AiWorkbook repaired = f.workbooks.selectById(w, 1L);
        assertEquals(branch, repaired.getCurrentBranchId().longValue());
        assertEquals("A3+A1 可证明时必须补本工作簿 head", 1L, repaired.getVersion().longValue());
        assertEquals(branch, f.runs.workspace(w, 1L).path("branchId").asLong());
        assertTrue(f.runs.readOnlySnapshot(w, 1L).has("snapshot"));
        BatchWriteService batch = new BatchWriteService(new AgentStore(f.db), f.guard, f.workbooks, f.versions,
            f.tx.getTransactionManager());
        assertEquals(0L, batch.listPlans(w, branch, 1L, 1, 10).path("total").asLong());
        try {
            Method current = BatchWriteService.class.getDeclaredMethod("current", ObjectNode.class);
            current.setAccessible(true);
            Object state = current.invoke(batch, obj().put("workbookId", w).put("branchId", branch).put("userId", 1L));
            assertEquals(branch, ((Number) ((Map<?, ?>) ((Map<?, ?>) state).get("branch")).get("branchId")).longValue());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        ControlledWriteService controlled = new ControlledWriteService(new AgentStore(f.db), f.guard,
            f.workbooks, f.versions, f.tx.getTransactionManager());
        inject(controlled, "enabled", true);
        inject(controlled, "b8EffectEnabled", true);
        inject(controlled, "b9ResultEnabled", true);
        assertEquals(0, controlled.resultArtifacts(w, 1L).size());
        assertEquals(0, controlled.readOnlyResults(w, 1L).path("items").size());

        WorkingStateRequest save = new WorkingStateRequest();
        save.setBranchId(branch);
        save.setBaseVersion(f.db.queryForObject("select version from ai_workbook_branch where branch_id=?", Long.class, branch));
        save.setBaseCommitId(normalHead);
        save.setExpectedDraftVersion(-1L);
        save.setLoadedRevision(hash(parse("{}")));
        save.setContent("{\"a\":1}");
        save.setPlannedActions(new ArrayList<>());
        save.setExecutedChanges(new ArrayList<>());
        R<Map<String, Object>> saved = f.service.saveWorkingState(w, save);
        assertEquals(saved.getMsg(), 200, saved.getCode());

        assertEquals("反例不得新增 run", runBefore,
            f.db.queryForObject("select count(*) from ai_agent_run where workbook_id=?", Integer.class, w).intValue());
        assertTrue("正常对照允许草稿", f.db.queryForObject(
            "select count(*) from ai_workbook_working_state where workbook_id=?", Integer.class, w) > stateBefore);
    }
}
