package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.WorkbookVersionMapper;
import com.ruoyi.ai.service.impl.WorkbookVersionServiceImpl;
import com.ruoyi.common.core.context.SecurityContextHolder;
import com.ruoyi.common.core.domain.R;
import junit.framework.TestCase;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import static com.ruoyi.ai.agent.AgentJson.obj;

/**
 * 2026-12-04/05 端到端缺陷回归：readOnlySnapshot / workspace / create / 写路径 current 的分支解析。
 * currentBranchId 为空或失效时兜底 main；两者都没有才报 BRANCH_NOT_INITIALIZED。
 * 纯函数 + 最小装配（假 mapper / 假事务管理器），不连数据库、不构造 run。
 */
public class AgentRunBranchResolutionTest extends TestCase {
    private static final PlatformTransactionManager MANAGER = new PlatformTransactionManager() {
        public TransactionStatus getTransaction(TransactionDefinition definition) { return null; }
        public void commit(TransactionStatus status) { }
        public void rollback(TransactionStatus status) { }
    };

    private static Map<String, Object> branch(long id) {
        Map<String, Object> branch = new HashMap<>();
        branch.put("branchId", id);
        branch.put("branchName", id == 33L ? "main" : "branch-" + id);
        return branch;
    }

    private static final class Lookup implements AgentRunService.ReadOnlyBranchLookup {
        final Map<String, Object> byIdResult;
        final Map<String, Object> mainResult;
        int byIdCalls;
        int mainCalls;
        Long lastBranchId;

        Lookup(Map<String, Object> byIdResult, Map<String, Object> mainResult) {
            this.byIdResult = byIdResult;
            this.mainResult = mainResult;
        }

        public Map<String, Object> byId(long workbook, long branchId, long userId) {
            byIdCalls++;
            lastBranchId = branchId;
            return byIdResult;
        }

        public Map<String, Object> main(long workbook, long userId) {
            mainCalls++;
            return mainResult;
        }
    }

    public void testCurrentBranchHitIsUsedWithoutQueryingMain() {
        Lookup lookup = new Lookup(branch(7L), branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveReadOnlyBranch(30L, 1L, 7L, lookup);
        assertEquals(7L, resolved.get("branchId"));
        assertEquals(1, lookup.byIdCalls);
        assertEquals(7L, lookup.lastBranchId.longValue());
        assertEquals("当前分支命中时不得再查 main", 0, lookup.mainCalls);
    }

    public void testNullCurrentBranchFallsBackToMain() {
        Lookup lookup = new Lookup(branch(7L), branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveReadOnlyBranch(30L, 1L, null, lookup);
        assertEquals(33L, resolved.get("branchId"));
        assertEquals("currentBranchId 为空时不应按 0 查分支", 0, lookup.byIdCalls);
        assertEquals(1, lookup.mainCalls);
    }

    public void testStaleCurrentBranchFallsBackToMain() {
        Lookup lookup = new Lookup(null, branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveReadOnlyBranch(30L, 1L, 99L, lookup);
        assertEquals(33L, resolved.get("branchId"));
        assertEquals(1, lookup.byIdCalls);
        assertEquals(1, lookup.mainCalls);
    }

    public void testNoUsableBranchIsExplicitBranchNotInitialized() {
        Lookup lookup = new Lookup(null, null);
        try {
            AgentRunService.resolveReadOnlyBranch(30L, 1L, null, lookup);
            fail("无分支时必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
            assertTrue(expected.getMessage(), expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
            assertFalse("不得再混用无权访问文案", expected.getMessage().contains("无权访问"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("workbookId=30"));
        }
    }

    public void testWorkbookUnavailableMessageDoesNotLeakExistence() {
        assertEquals("AI_WORKBOOK_UNAVAILABLE: 工作簿不存在或无权访问", AgentRunService.WORKBOOK_UNAVAILABLE);
        assertFalse(AgentRunService.WORKBOOK_UNAVAILABLE.contains("NOT_FOUND"));
        assertFalse(AgentRunService.WORKBOOK_UNAVAILABLE.contains("FORBIDDEN"));
        assertFalse(AgentRunService.WORKBOOK_UNAVAILABLE.contains("workbookId"));
    }

    // ---------------- workspace()/create()/写路径：仅 null 兜底 main ----------------

    public void testFallbackOnNullUsesMainWhenCurrentBranchIsNull() {
        Lookup lookup = new Lookup(branch(7L), branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveBranchFallbackOnNull(30L, 1L, null, lookup);
        assertEquals(33L, AgentRunService.branchId(resolved, 30L));
        assertEquals("currentBranchId 为 null 时不得按 0 查分支", 0, lookup.byIdCalls);
        assertEquals(1, lookup.mainCalls);
    }

    public void testFallbackOnNullUsesCurrentBranchAndNeverQueriesMain() {
        Lookup lookup = new Lookup(branch(7L), branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveBranchFallbackOnNull(30L, 1L, 7L, lookup);
        assertEquals(7L, AgentRunService.branchId(resolved, 30L));
        assertEquals(1, lookup.byIdCalls);
        assertEquals("currentBranchId 非空且命中时不得兜底 main", 0, lookup.mainCalls);
    }

    public void testFallbackOnNullDoesNotSilentlySwitchStaleCurrentToMain() {
        Lookup lookup = new Lookup(null, branch(33L));
        Map<String, Object> resolved = AgentRunService.resolveBranchFallbackOnNull(30L, 1L, 99L, lookup);
        assertEquals("currentBranchId 非空但失效时必须交给调用方按原契约拒绝，不得回退 main", null, resolved);
        assertEquals(1, lookup.byIdCalls);
        assertEquals(0, lookup.mainCalls);
    }

    public void testRequestedBranchMustMatchResolvedMainOrCurrent() {
        Map<String, Object> main = branch(33L);
        assertTrue(AgentRunService.requestedBranchMatches(main, 33L, 30L));
        assertFalse(AgentRunService.requestedBranchMatches(main, 44L, 30L));
        assertFalse(AgentRunService.requestedBranchMatches(null, 33L, 30L));
        Map<String, Object> current = branch(7L);
        assertTrue(AgentRunService.requestedBranchMatches(current, 7L, 30L));
        assertFalse(AgentRunService.requestedBranchMatches(current, 33L, 30L));
    }

    public void testFallbackOnNullWithoutMainIsBranchNotInitialized() {
        Lookup lookup = new Lookup(branch(7L), null);
        try {
            AgentRunService.resolveBranchFallbackOnNull(30L, 1L, null, lookup);
            fail("currentBranchId 为空且无 main 时必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("workbookId=30"));
        }
    }

    public void testWorkspaceAssemblyResolvesMainWhenCurrentBranchIdNull() {
        Map<String, Object> main = branch(33L);
        main.put("version", 1);
        main.put("headCommitId", "c1");
        main.put("createdTime", new java.util.Date(2000L));
        main.put("branchName", "main");
        AiWorkbook workbook = new AiWorkbook();
        workbook.setWorkbookId(30L);
        workbook.setUserId(1L);
        workbook.setCurrentBranchId(null);
        workbook.setContent("{}");
        workbook.setContentHash(com.ruoyi.ai.util.ContentHashUtils.sha256("{}"));
        workbook.setVersion(1L);
        workbook.setCreateTime(new java.util.Date(1000L));

        AiWorkbookMapper workbooks = (AiWorkbookMapper) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[]{AiWorkbookMapper.class}, (proxy, method, args) -> {
                String name = method.getName();
                if ("selectById".equals(name) || "selectByIdForUpdate".equals(name)) return workbook;
                if ("countByIdAndUserId".equals(name)) return 1;
                return defaultReturn(method.getReturnType());
            });
        WorkbookVersionMapper versions = (WorkbookVersionMapper) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[]{WorkbookVersionMapper.class}, (proxy, method, args) -> {
                String name = method.getName();
                if ("selectMainBranch".equals(name) || "selectBranchForUpdate".equals(name)) return main;
                if ("selectCommitById".equals(name)) {
                    Map<String, Object> commit = new java.util.HashMap<>();
                    commit.put("commitId", String.valueOf(args[0]));
                    commit.put("workbookId", 30L);
                    commit.put("branchId", 33L);
                    commit.put("createdTime", new java.util.Date(3000L));
                    return commit;
                }
                if ("selectInitCommitCreatedTime".equals(name)) return new java.util.Date(2000L);
                if ("selectInitCommit".equals(name)) {
                    Map<String, Object> init = new java.util.HashMap<>();
                    init.put("commitId", "init1");
                    init.put("workbookId", 30L);
                    init.put("branchId", 33L);
                    init.put("operationId", "init:30:1000");
                    init.put("afterHash", com.ruoyi.ai.util.ContentHashUtils.sha256("{}"));
                    return init;
                }
                if ("selectSnapshotByCommitId".equals(name)) return null;
                if ("selectBranch".equals(name) || "selectWorkingStateForUpdate".equals(name) || "selectWorkingState".equals(name)) return null;
                return defaultReturn(method.getReturnType());
            });
        AgentWriteGuard guard = new AgentWriteGuard(null) {
            @Override
            public void lock(Long workbookId, Long userId) { }
        };
        AgentRunService runs = new AgentRunService(new AgentStore(new org.springframework.jdbc.core.JdbcTemplate(
            new org.springframework.jdbc.datasource.DriverManagerDataSource())), guard, null, workbooks, versions, null, MANAGER);

        ObjectNode workspace = runs.workspace(30L, 1L);
        assertEquals(33L, workspace.path("branchId").asLong());
        assertEquals("main", workspace.path("branchName").asText());
        assertEquals(30L, workspace.path("workbookId").asLong());
        assertTrue(workspace.path("workingState").isNull());
    }

    /** P1-1：不存在 / 他人工作簿的 workspace、readOnlySnapshot、create、version status 响应必须逐字段一致。 */
    public void testWorkbookUnavailableIsIdenticalForMissingAndOtherOwner() throws Exception {
        SecurityContextHolder.setUserId("1");
        SecurityContextHolder.setUserName("probe");
        AiWorkbook otherOwner = new AiWorkbook();
        otherOwner.setWorkbookId(30L);
        otherOwner.setUserId(2L);
        otherOwner.setCurrentBranchId(33L);
        otherOwner.setContent("{}");
        AiWorkbookMapper missing = workbookMapper(null);
        AiWorkbookMapper forbidden = workbookMapper(otherOwner);

        AgentRunService missingRuns = runs(missing);
        AgentRunService forbiddenRuns = runs(forbidden);
        String missingReadOnly = errorOf(() -> missingRuns.readOnlySnapshot(30L, 1L));
        String forbiddenReadOnly = errorOf(() -> forbiddenRuns.readOnlySnapshot(30L, 1L));
        String missingWorkspace = errorOf(() -> missingRuns.workspace(30L, 1L));
        String forbiddenWorkspace = errorOf(() -> forbiddenRuns.workspace(30L, 1L));
        ObjectNode request = obj().put("goal", "probe").put("requestId", "probe-" + System.nanoTime())
            .put("workbookId", 30L).put("branchId", 33L);
        String missingCreate = errorOf(() -> missingRuns.create(request, 1L));
        String forbiddenCreate = errorOf(() -> forbiddenRuns.create(request, 1L));

        assertEquals(AgentRunService.WORKBOOK_UNAVAILABLE, missingReadOnly);
        assertEquals(missingReadOnly, forbiddenReadOnly);
        assertEquals(missingReadOnly, missingWorkspace);
        assertEquals(missingReadOnly, forbiddenWorkspace);
        assertEquals(missingReadOnly, missingCreate);
        assertEquals(missingReadOnly, forbiddenCreate);
        assertFalse(missingReadOnly.contains("workbookId"));

        R<Map<String, Object>> missingStatus = versionStatus(missing);
        R<Map<String, Object>> forbiddenStatus = versionStatus(forbidden);
        assertEquals(409, missingStatus.getCode());
        assertEquals(missingStatus.getCode(), forbiddenStatus.getCode());
        assertEquals(missingStatus.getMsg(), forbiddenStatus.getMsg());
        assertEquals(AgentRunService.WORKBOOK_UNAVAILABLE, missingStatus.getMsg());
        assertNull(missingStatus.getData());
        assertNull(forbiddenStatus.getData());
    }

    private static AgentRunService runs(AiWorkbookMapper mapper) throws Exception {
        AgentWriteGuard guard = new AgentWriteGuard(null);
        inject(guard, "enabled", true);
        return new AgentRunService(null, guard, null, mapper, null, null, MANAGER);
    }

    private static R<Map<String, Object>> versionStatus(AiWorkbookMapper mapper) throws Exception {
        WorkbookVersionServiceImpl service = new WorkbookVersionServiceImpl();
        inject(service, "workbookMapper", mapper);
        return service.status(30L);
    }

    private static AiWorkbookMapper workbookMapper(AiWorkbook otherOwner) {
        return (AiWorkbookMapper) Proxy.newProxyInstance(
            AgentRunBranchResolutionTest.class.getClassLoader(), new Class[]{AiWorkbookMapper.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if (("selectById".equals(name) || "selectByIdForUpdate".equals(name)) && args != null && args.length == 2) {
                    Long user = (Long) args[1];
                    return otherOwner != null && user != null && user.longValue() == otherOwner.getUserId() ? otherOwner : null;
                }
                return defaultReturn(method.getReturnType());
            });
    }

    private static String errorOf(Runnable action) {
        try {
            action.run();
            fail("expected AI_WORKBOOK_UNAVAILABLE");
            return null;
        } catch (IllegalArgumentException expected) {
            return expected.getMessage();
        }
    }

    private static void inject(Object target, String field, Object value) throws Exception {
        Field declared = target.getClass().getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(target, value);
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        return null;
    }
}
