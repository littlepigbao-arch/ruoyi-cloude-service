package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.WorkbookVersionMapper;
import junit.framework.TestCase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 选项 A（只读 fallback）离线装配测试：C2 current/listPlans 与 B9/C4-A 结果列表在
 * currentBranchId=null 时使用 main；非空语义不变；无 main 报 BRANCH_NOT_INITIALIZED。
 * 使用假 mapper/假 JdbcTemplate/假 guard，不连数据库。
 */
public class C2B9BranchFallbackTest extends TestCase {
    private static final PlatformTransactionManager MANAGER = new PlatformTransactionManager() {
        public TransactionStatus getTransaction(TransactionDefinition definition) { return null; }
        public void commit(TransactionStatus status) { }
        public void rollback(TransactionStatus status) { }
    };

    private static final class Lookup implements BranchResolution.Lookup {
        final Map<String, Object> main;
        int mainCalls;
        int byIdCalls;
        Lookup(Map<String, Object> main) { this.main = main; }
        public Map<String, Object> byId(long workbook, long branchId, long userId) { byIdCalls++; return null; }
        public Map<String, Object> main(long workbook, long userId) { mainCalls++; return main; }
    }

    private static final List<Long> BRANCH_READS = new ArrayList<>();

    private static Map<String, Object> branch(long id) {
        Map<String, Object> branch = new HashMap<>();
        branch.put("branchId", id);
        branch.put("branchName", id == 33L ? "main" : "draft/1");
        branch.put("version", 1L);
        branch.put("headCommitId", "c1");
        branch.put("createdTime", new java.util.Date(2000L));
        return branch;
    }

    private static AiWorkbook workbook(Long currentBranchId) {
        AiWorkbook workbook = new AiWorkbook();
        workbook.setWorkbookId(30L);
        workbook.setUserId(1L);
        workbook.setCurrentBranchId(currentBranchId);
        workbook.setContent("{}");
        workbook.setContentHash(com.ruoyi.ai.util.ContentHashUtils.sha256("{}"));
        workbook.setVersion(0L);
        workbook.setCreateTime(new java.util.Date(1000L));
        return workbook;
    }

    private static BranchLineage.Lookup lineageOk() {
        return new BranchLineage.Lookup() {
            public Map<String, Object> commitById(String commitId) {
                Map<String, Object> commit = new HashMap<>();
                commit.put("commitId", commitId);
                commit.put("workbookId", 30L);
                commit.put("branchId", 33L);
                commit.put("createdTime", new java.util.Date(3000L));
                return commit;
            }
            public Map<String, Object> initCommit(long workbookId, long branchId) {
                Map<String, Object> init = new HashMap<>();
                init.put("commitId", "init1");
                init.put("workbookId", 30L);
                init.put("branchId", 33L);
                init.put("operationId", "init:30:1000");
                init.put("afterHash", com.ruoyi.ai.util.ContentHashUtils.sha256("{}"));
                return init;
            }
            public java.util.Date initCommitCreatedTime(long workbookId, long branchId) { return new java.util.Date(2000L); }
            public Map<String, Object> snapshotByCommit(String commitId) { return null; }
        };
    }

    private static void inject(Object target, String field, Object value) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field declared = type.getDeclaredField(field);
                declared.setAccessible(true);
                declared.set(target, value);
                return;
            } catch (NoSuchFieldException notHere) {
                type = type.getSuperclass();
            } catch (Exception e) {
                throw new IllegalStateException("inject failed: " + field + " on " + target.getClass(), e);
            }
        }
        throw new IllegalStateException("inject failed: field " + field + " not found on " + target.getClass());
    }

    private static Object invoke(Object target, String method, Class<?>[] types, Object... args) {
        try {
            java.lang.reflect.Method declared = target.getClass().getDeclaredMethod(method, types);
            declared.setAccessible(true);
            return declared.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            throw new RuntimeException(e.getCause());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static AiWorkbookMapper workbookMapper(AiWorkbook book) {
        return (AiWorkbookMapper) Proxy.newProxyInstance(
            C2B9BranchFallbackTest.class.getClassLoader(), new Class[]{AiWorkbookMapper.class},
            (proxy, method, args) -> {
                if (("selectById".equals(method.getName()) || "selectByIdForUpdate".equals(method.getName()))
                    && args != null && args.length == 2) return book;
                return defaultValue(method.getReturnType());
            });
    }

    private static WorkbookVersionMapper versionMapper(Map<String, Object> main, Map<String, Object> branch) {
        return (WorkbookVersionMapper) Proxy.newProxyInstance(
            C2B9BranchFallbackTest.class.getClassLoader(), new Class[]{WorkbookVersionMapper.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if ("selectMainBranch".equals(name)) return main;
                if ("selectCommitById".equals(name)) {
                    Map<String, Object> commit = new HashMap<>();
                    commit.put("commitId", String.valueOf(args[0]));
                    commit.put("workbookId", 30L);
                    commit.put("branchId", 33L);
                    commit.put("createdTime", new java.util.Date(3000L));
                    return commit;
                }
                if ("selectInitCommitCreatedTime".equals(name)) return new java.util.Date(2000L);
                if ("selectInitCommit".equals(name)) {
                    Map<String, Object> init = new HashMap<>();
                    init.put("commitId", "init1");
                    init.put("workbookId", 30L);
                    init.put("branchId", 33L);
                    init.put("operationId", "init:30:1000");
                    init.put("afterHash", com.ruoyi.ai.util.ContentHashUtils.sha256("{}"));
                    return init;
                }
                if ("selectSnapshotByCommitId".equals(name)) return null;
                if ("selectBranch".equals(name) || "selectBranchForUpdate".equals(name)
                    || "selectWorkingStateForUpdate".equals(name)) {
                    if (args != null && args.length >= 2 && args[1] instanceof Long) BRANCH_READS.add((Long) args[1]);
                    return "selectWorkingStateForUpdate".equals(name) ? null : branch;
                }
                return defaultValue(method.getReturnType());
            });
    }

    private static JdbcTemplate stubJdbc() {
        return new JdbcTemplate(new DriverManagerDataSource()) {
            @Override public List<Map<String, Object>> queryForList(String sql, Object... args) {
                return new ArrayList<>();
            }
            @Override public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                return new ArrayList<>();
            }
            @Override public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                Object value = requiredType == Long.class ? 0L : requiredType == Integer.class ? 0 : null;
                return requiredType.cast(value);
            }
        };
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

    // ---------------------------------------------------------------- helpers

    public void testBranchResolutionHelperSemantics() {
        Lookup lookup = new Lookup(branch(33L));
        assertEquals(33L, BatchWriteService.activeBranchId(workbook(null), 1L, lookup, lineageOk()));
        assertEquals(1, lookup.mainCalls);
        assertEquals(33L, ControlledWriteService.activeBranchId(workbook(null), 1L, lookup, lineageOk()));

        Lookup noMain = new Lookup(null);
        try {
            BatchWriteService.activeBranchId(workbook(null), 1L, noMain, lineageOk());
            fail("无 main 必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
        }

        Lookup notCalled = new Lookup(branch(33L));
        assertEquals(33L, BatchWriteService.activeBranchId(workbook(33L), 1L, notCalled, lineageOk()));
        assertEquals(33L, ControlledWriteService.activeBranchId(workbook(33L), 1L, notCalled, lineageOk()));
        assertEquals("currentBranchId 非空时不得查 main", 0, notCalled.mainCalls);

        assertEquals("currentBranchId 非空即使失效也不回退", 99L,
            BatchWriteService.activeBranchId(workbook(99L), 1L, new Lookup(branch(33L)), lineageOk()));
    }

    // ---------------------------------------------------------------- C2 current

    public void testBatchCurrentUsesMainWhenWorkbookPointerNull() {
        BRANCH_READS.clear();
        AiWorkbook book = workbook(null);
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(book), versionMapper(branch(33L), branch(33L)), MANAGER);
        Object r = invoke(service, "current", new Class[]{ObjectNode.class},
            obj().put("workbookId", 30L).put("branchId", 33L).put("userId", 1L));
        Map<?, ?> state = (Map<?, ?>) r;
        assertEquals(33L, ((Number) ((Map<?, ?>) state.get("branch")).get("branchId")).longValue());
        assertTrue("后续查询必须使用解析出的 main", BRANCH_READS.contains(33L));
        assertEquals("必须用解析出的 main 读取草稿", "{}", state.get("content"));
    }

    public void testBatchCurrentNonNullNormalUnchanged() {
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(workbook(33L)), versionMapper(branch(33L), branch(33L)), MANAGER);
        Object r = invoke(service, "current", new Class[]{ObjectNode.class},
            obj().put("workbookId", 30L).put("branchId", 33L).put("userId", 1L));
        Map<?, ?> state = (Map<?, ?>) r;
        assertEquals(33L, ((Number) ((Map<?, ?>) state.get("branch")).get("branchId")).longValue());
        assertEquals(1L, ((Number) ((Map<?, ?>) state.get("branch")).get("version")).longValue());
        assertEquals(-1L, ((Number) state.get("draftVersion")).longValue());
        assertEquals("{}", state.get("content"));
    }

    public void testBatchCurrentRejectsMismatchWithoutMainLookup() {
        AiWorkbook book = workbook(33L);
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(book), versionMapper(branch(33L), branch(33L)), MANAGER);
        try {
            invoke(service, "current", new Class[]{ObjectNode.class},
                obj().put("workbookId", 30L).put("branchId", 44L).put("userId", 1L));
            fail("非空且不一致必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("WRITE_VERSION_CONFLICT"));
        }
    }

    public void testBatchCurrentNoMainIsBranchNotInitialized() {
        AiWorkbook book = workbook(null);
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(book), versionMapper(null, null), MANAGER);
        try {
            invoke(service, "current", new Class[]{ObjectNode.class},
                obj().put("workbookId", 30L).put("branchId", 33L).put("userId", 1L));
            fail("无 main 必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
        }
    }

    // ---------------------------------------------------------------- C2 listPlans

    public void testBatchListPlansUsesMainWhenWorkbookPointerNull() {
        BRANCH_READS.clear();
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(workbook(null)), versionMapper(branch(33L), branch(33L)), MANAGER);
        ObjectNode page = service.listPlans(30L, 33L, 1L, 1, 10);
        assertEquals(0L, page.path("total").asLong());
        assertEquals(0, page.path("items").size());
        assertTrue("列表查询必须使用解析出的 main", BRANCH_READS.contains(33L));
    }

    public void testBatchListPlansRejectsOtherBranchWithoutMainLookup() {
        BatchWriteService service = new BatchWriteService(new AgentStore(stubJdbc()), null,
            workbookMapper(workbook(33L)), versionMapper(branch(33L), branch(33L)), MANAGER);
        try {
            service.listPlans(30L, 44L, 1L, 1, 10);
            fail("非空且不一致必须保持 BATCH_PLAN_NOT_FOUND");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("BATCH_PLAN_NOT_FOUND"));
        }
    }

    // ---------------------------------------------------------------- B9/C4-A lists

    private ControlledWriteService controlled(AiWorkbook book, boolean withMain) {
        AgentWriteGuard guard = new AgentWriteGuard(null) {
            @Override public void lock(Long workbookId, Long userId) { }
        };
        inject(guard, "enabled", true);
        ControlledWriteService service = new ControlledWriteService(new AgentStore(stubJdbc()), guard,
            workbookMapper(book), versionMapper(withMain ? branch(33L) : null, branch(33L)), MANAGER);
        inject(service, "enabled", true);
        inject(service, "b8EffectEnabled", true);
        inject(service, "b9ResultEnabled", true);
        return service;
    }

    public void testResultListsUseMainWhenWorkbookPointerNull() {
        BRANCH_READS.clear();
        ControlledWriteService service = controlled(workbook(null), true);
        ArrayNode artifacts = service.resultArtifacts(30L, 1L);
        assertEquals(0, artifacts.size());
        ObjectNode preview = service.readOnlyResults(30L, 1L);
        assertEquals(0, preview.path("items").size());
        assertEquals(0L, preview.path("excluded").path("totalCandidates").asLong());
        assertTrue("B9/C4-A 必须使用解析出的 main 读取草稿", BRANCH_READS.contains(33L));
    }

    public void testResultListsKeepCurrentBranchWhenPointerPresent() {
        ControlledWriteService service = controlled(workbook(33L), true);
        assertEquals(0, service.resultArtifacts(30L, 1L).size());
        assertEquals(0, service.readOnlyResults(30L, 1L).path("items").size());
    }

    public void testResultListsWithoutMainAreBranchNotInitialized() {
        ControlledWriteService service = controlled(workbook(null), false);
        try {
            service.resultArtifacts(30L, 1L);
            fail("B9 无 main 必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
        }
        try {
            service.readOnlyResults(30L, 1L);
            fail("C4-A 无 main 必须报 BRANCH_NOT_INITIALIZED");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("BRANCH_NOT_INITIALIZED"));
        }
    }
}
