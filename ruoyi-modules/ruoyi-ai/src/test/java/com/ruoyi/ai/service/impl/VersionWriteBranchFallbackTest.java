package com.ruoyi.ai.service.impl;

import com.ruoyi.ai.agent.AgentWriteGuard;
import com.ruoyi.ai.agent.BranchLineage;
import com.ruoyi.ai.agent.WriteManifest;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.domain.dto.CommitRequest;
import com.ruoyi.ai.domain.dto.WorkingStateRequest;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.WorkbookVersionMapper;
import com.ruoyi.ai.util.ContentHashUtils;
import com.ruoyi.common.core.context.SecurityContextHolder;
import com.ruoyi.common.core.domain.R;
import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 2026-12-05：版本写入端点（saveWorkingState/commit）的 null 分支兜底回归。
 * 真实 WorkbookVersionServiceImpl + 假 mapper/假事务上下文；不连数据库。
 */
public class VersionWriteBranchFallbackTest extends TestCase {
    private static final String WORKBOOK_CONTENT = "{}";
    private static final String LOADED_REVISION = ContentHashUtils.sha256(WORKBOOK_CONTENT);

    private static final class Fixture {
        AiWorkbook workbook;
        Map<String, Object> mainBranch;
        Map<Long, Map<String, Object>> branches = new HashMap<>();
        List<Map<String, Object>> drafts = new ArrayList<>();
        int draftIndex;
        Map<String, Object> insertedState;
        int mainCalls;
        int branchCalls;
        int commitByIdCalls;
        Map<String, Object> prior;
        Date commitCreated = new Date(3000L);
        Date initCreated = new Date(2000L);
        String initOperationId = "init:30:1000";
        String initAfterHash = ContentHashUtils.sha256("{}");
        WorkbookVersionServiceImpl service = new WorkbookVersionServiceImpl();

        Fixture(Long currentBranchId, boolean withMain) {
            workbook = new AiWorkbook();
            workbook.setWorkbookId(30L);
            workbook.setUserId(1L);
            workbook.setCurrentBranchId(currentBranchId);
            workbook.setContent(WORKBOOK_CONTENT);
            workbook.setContentHash(ContentHashUtils.sha256(WORKBOOK_CONTENT));
            workbook.setVersion(1L);
            workbook.setCreateTime(new java.util.Date(1000L));
            mainBranch = withMain ? branch(33L) : null;
            if (withMain) branches.put(33L, mainBranch);
            WorkbookVersionMapper versions = (WorkbookVersionMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{WorkbookVersionMapper.class}, versionHandler());
            AiWorkbookMapper workbooks = (AiWorkbookMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{AiWorkbookMapper.class}, workbookHandler());
            inject(service, "versionMapper", versions);
            inject(service, "workbookMapper", workbooks);
            inject(service, "agentWriteGuard", new AgentWriteGuard(null) {
                @Override
                public void manual(Long workbookId, Long userId) { }
            });
        }

        private static Map<String, Object> branch(long id) {
            Map<String, Object> branch = new HashMap<>();
            branch.put("branchId", id);
            branch.put("branchName", id == 33L ? "main" : "draft/b1");
            branch.put("version", 1L);
            branch.put("headCommitId", "c1");
            branch.put("createdTime", new java.util.Date(2000L));
            return branch;
        }

        private InvocationHandler versionHandler() {
            return (proxy, method, args) -> {
                String name = method.getName();
                if ("selectMainBranch".equals(name)) { mainCalls++; return mainBranch; }
                if ("selectBranch".equals(name) || "selectBranchForUpdate".equals(name)) {
                    branchCalls++;
                    Long id = (Long) args[1];
                    return branches.get(id);
                }
                if ("selectWorkingStateForUpdate".equals(name)) {
                    return draftIndex < drafts.size() ? drafts.get(draftIndex++) : null;
                }
                if ("insertWorkingState".equals(name)) {
                    insertedState = (Map<String, Object>) args[0];
                    return 1;
                }
                if ("selectCommitByOperation".equals(name)) return prior;
                if ("selectCommitById".equals(name)) {
                    commitByIdCalls++;
                    Map<String, Object> commit = new HashMap<>();
                    commit.put("commitId", String.valueOf(args[0]));
                    commit.put("workbookId", 30L);
                    commit.put("branchId", 33L);
                    commit.put("createdTime", commitCreated);
                    return commit;
                }
                if ("selectInitCommitCreatedTime".equals(name)) return initCreated;
                if ("selectInitCommit".equals(name)) {
                    Map<String, Object> init = new HashMap<>();
                    init.put("commitId", "init1");
                    init.put("workbookId", 30L);
                    init.put("branchId", 33L);
                    init.put("operationId", initOperationId);
                    init.put("afterHash", initAfterHash);
                    return init;
                }
                if ("selectSnapshotByCommitId".equals(name)) return null;
                if ("selectCommit".equals(name) || "selectSnapshotByCommit".equals(name) || "selectWorkingState".equals(name)) return null;
                if ("selectCommitById".equals(name)) {
                    Map<String, Object> commit = new HashMap<>();
                    commit.put("commitId", String.valueOf(args[0]));
                    commit.put("workbookId", 30L);
                    commit.put("branchId", 33L);
                    commit.put("createdTime", new java.util.Date(3000L));
                    return commit;
                }
                if ("selectInitCommitCreatedTime".equals(name)) return new java.util.Date(2000L);
                if ("selectSnapshotByCommitId".equals(name)) return null;
                if ("selectNextCommitNo".equals(name)) return 1L;
                if ("selectBranches".equals(name) || "selectCommits".equals(name)) return new ArrayList<>();
                if ("insertCommit".equals(name) || "insertSnapshot".equals(name) || "insertBranch".equals(name)
                    || "updateBranchHead".equals(name) || "deleteWorkingState".equals(name)
                    || "upsertWorkingState".equals(name) || "updateWorkingStateCas".equals(name)) return 1;
                return defaultValue(method.getReturnType());
            };
        }

        private InvocationHandler workbookHandler() {
            return (proxy, method, args) -> {
                String name = method.getName();
                if ("selectById".equals(name) || "selectByIdForUpdate".equals(name)) return workbook;
                if ("countById".equals(name) || "countByIdAndUserId".equals(name)) return 1;
                if ("updateVersionPointers".equals(name)) return 1;
                return defaultValue(method.getReturnType());
            };
        }
    }

    protected void setUp() {
        SecurityContextHolder.setUserId("1");
        SecurityContextHolder.setUserName("version-test");
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field declared = target.getClass().getDeclaredField(field);
            declared.setAccessible(true);
            declared.set(target, value);
        } catch (Exception e) {
            throw new IllegalStateException("inject failed: " + field, e);
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == boolean.class) return false;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        return null;
    }

    private static WorkingStateRequest saveRequest(Long branchId) {
        WorkingStateRequest request = new WorkingStateRequest();
        request.setBranchId(branchId);
        request.setBaseVersion(1L);
        request.setBaseCommitId("c1");
        request.setExpectedDraftVersion(-1L);
        request.setLoadedRevision(LOADED_REVISION);
        request.setContent("{\"a\":1}");
        request.setPlannedActions(new ArrayList<>());
        request.setExecutedChanges(new ArrayList<>());
        return request;
    }

    private static CommitRequest commitRequest(Long branchId) {        CommitRequest request = new CommitRequest();
        request.setBranchId(branchId);
        request.setCommitMessage("save");
        request.setOperationId("op-" + branchId);
        request.setBaseVersion(1L);
        request.setBaseCommitId("c1");
        request.setExpectedDraftVersion(-1L);
        request.setLoadedRevision(LOADED_REVISION);
        request.setContent("{\"a\":1}");
        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> change = new HashMap<>();
        change.put("kind", "manual");
        changes.add(change);
        request.setExecutedChanges(changes);
        return request;
    }

    private static Map<String, Object> priorFor(CommitRequest request) throws Exception {
        String requestHash = WriteManifest.digest(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(request));
        Map<String, Object> prior = new HashMap<>();
        prior.put("commitId", "prior-commit");
        prior.put("validationJson", "{\"requestHash\":\"" + requestHash + "\",\"hashVerified\":true,\"branchVersionAfter\":1,\"workbookVersionAfter\":1}");
        return prior;
    }

    // ---------------------------------------------------------------- commit idempotency order (P1-2)

    public void testCommitNullPointerChecksLineageBeforeIdempotentPriorReturn() {
        Fixture fixture = new Fixture(null, true);
        fixture.commitCreated = new Date(1000L - 25L * 24L * 60L * 60L * 1000L);
        fixture.initOperationId = "init-old-uuid";
        R<Map<String, Object>> result = fixture.service.commit(30L, commitRequest(33L));
        assertEquals(409, result.getCode());
        assertEquals(BranchLineage.MISMATCH, result.getMsg());
        assertTrue("血缘查询必须先发生", fixture.commitByIdCalls > 0);
    }

    public void testCommitNullPointerNormalIdempotentReturnsPriorAfterValidation() throws Exception {
        Fixture fixture = new Fixture(null, true);
        CommitRequest request = commitRequest(33L);
        fixture.prior = priorFor(request);
        R<Map<String, Object>> result = fixture.service.commit(30L, request);
        assertEquals(result.getMsg(), 200, result.getCode());
        assertEquals("prior-commit", result.getData().get("commitId"));
        assertEquals(Boolean.FALSE, result.getData().get("created"));
    }

    public void testCommitNonNullIdempotentStillReturnsPriorWithoutLineageQuery() throws Exception {
        Fixture fixture = new Fixture(33L, true);
        CommitRequest request = commitRequest(33L);
        fixture.prior = priorFor(request);
        R<Map<String, Object>> result = fixture.service.commit(30L, request);
        assertEquals(result.getMsg(), 200, result.getCode());
        assertEquals("prior-commit", result.getData().get("commitId"));
        assertEquals("非空正常幂等路径保持原快速返回", 0, fixture.commitByIdCalls);
    }

    /** A3/A1 后：60 秒旧历史（无当前标记）必须拒绝，不再是基线 200。 */
    public void testCommitNullPointerSixtySecondOldHistoryIsRejected() {
        Fixture fixture = new Fixture(null, true);
        long old = 1000L - 60_000L;
        fixture.mainBranch.put("createdTime", new Date(old));
        fixture.branches.get(33L).put("createdTime", new Date(old));
        fixture.commitCreated = new Date(old);
        fixture.initCreated = new Date(old);
        fixture.initOperationId = "init-old-uuid";
        CommitRequest request = commitRequest(33L);
        R<Map<String, Object>> result = fixture.service.commit(30L, request);
        assertEquals(409, result.getCode());
        assertEquals(BranchLineage.MISMATCH, result.getMsg());
    }


    public void testSaveUsesMainWhenCurrentBranchIsNull() {
        Fixture fixture = new Fixture(null, true);
        Map<String, Object> saved = new HashMap<>();
        saved.put("branchId", 33L);
        saved.put("version", 0L);
        fixture.drafts.add(null);
        fixture.drafts.add(saved);

        R<Map<String, Object>> result = fixture.service.saveWorkingState(30L, saveRequest(33L));

        assertEquals(result.getMsg(), 200, result.getCode());
        assertEquals("currentBranchId=null 时必须用 main 作为活动分支", 33L, ((Number) fixture.insertedState.get("branchId")).longValue());
        assertEquals("必须解析 main", 1, fixture.mainCalls);
    }

    public void testSaveRejectsOtherBranchWhenCurrentIsNull() {
        Fixture fixture = new Fixture(null, true);
        R<Map<String, Object>> result = fixture.service.saveWorkingState(30L, saveRequest(44L));
        assertEquals(409, result.getCode());
        assertTrue(result.getMsg(), result.getMsg().contains("当前活动分支"));
        assertNull(fixture.insertedState);
    }

    public void testSaveRejectsMismatchWhenCurrentBranchIsNotNull() {
        Fixture fixture = new Fixture(33L, true);
        R<Map<String, Object>> result = fixture.service.saveWorkingState(30L, saveRequest(44L));
        assertEquals(409, result.getCode());
        assertEquals("currentBranchId 非空且不一致时必须拒绝", 0, fixture.mainCalls);
        assertNull(fixture.insertedState);
    }

    public void testSaveDoesNotFallbackToMainWhenCurrentBranchIsStale() {
        Fixture fixture = new Fixture(99L, true);
        R<Map<String, Object>> result = fixture.service.saveWorkingState(30L, saveRequest(99L));
        assertTrue("当前分支失效时不得回退 main，应报 BRANCH_NOT_INITIALIZED: " + result.getMsg(),
            result.getMsg() != null && result.getMsg().contains("BRANCH_NOT_INITIALIZED"));
        assertEquals(0, fixture.mainCalls);
        assertNull(fixture.insertedState);
    }

    public void testSaveWithoutMainIsBranchNotInitialized() {
        Fixture fixture = new Fixture(null, false);
        R<Map<String, Object>> result = fixture.service.saveWorkingState(30L, saveRequest(33L));
        assertTrue(result.getMsg(), result.getMsg() != null && result.getMsg().contains("BRANCH_NOT_INITIALIZED"));
        assertNull(fixture.insertedState);
    }

    // ---------------------------------------------------------------- commit

    public void testCommitUsesMainWhenCurrentBranchIsNull() {
        Fixture fixture = new Fixture(null, true);
        fixture.drafts.add(null);

        R<Map<String, Object>> result = fixture.service.commit(30L, commitRequest(33L));

        assertEquals(result.getMsg(), 200, result.getCode());
        assertEquals("commit 必须记录解析出的 main 分支", 33L, ((Number) result.getData().get("branchId")).longValue());
        assertEquals(1, fixture.mainCalls);
    }

    public void testCommitRejectsOtherBranchWhenCurrentIsNull() {
        Fixture fixture = new Fixture(null, true);
        R<Map<String, Object>> result = fixture.service.commit(30L, commitRequest(44L));
        assertEquals(409, result.getCode());
        assertTrue(result.getMsg(), result.getMsg().contains("活动分支已变化"));
    }

    public void testCommitRejectsMismatchWhenCurrentBranchIsNotNull() {
        Fixture fixture = new Fixture(33L, true);
        R<Map<String, Object>> result = fixture.service.commit(30L, commitRequest(44L));
        assertEquals(409, result.getCode());
        assertEquals(0, fixture.mainCalls);
    }
}
