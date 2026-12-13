package com.ruoyi.ai.service.impl;

import com.ruoyi.ai.agent.BranchLineage;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.WorkbookVersionMapper;
import com.ruoyi.ai.util.ContentHashUtils;
import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** B 阶段创建侧硬化：initializeWorkbook 血缘/补齐/幂等，createCommit 指针更新 0 行必须回滚抛错。 */
public class WorkbookInitHardeningTest extends TestCase {
    private static final class Fixture {
        AiWorkbook workbook = new AiWorkbook();
        Map<String, Object> main;
        int updateCalls;
        Long updatedBranch;
        String updatedHead;
        int pointerResult = 1;
        WorkbookVersionServiceImpl service = new WorkbookVersionServiceImpl();

        Fixture(boolean withMain, boolean goodLineage) {
            workbook.setWorkbookId(30L);
            workbook.setUserId(1L);
            workbook.setContent("{}");
            workbook.setContentHash(ContentHashUtils.sha256("{}"));
            workbook.setVersion(0L);
            workbook.setCreateTime(new Date(1000L));
            if (withMain) {
                main = new HashMap<>();
                main.put("branchId", 33L);
                main.put("workbookId", 30L);
                main.put("headCommitId", "c1");
                main.put("createdTime", new Date(2000L));
            }
            WorkbookVersionMapper versions = (WorkbookVersionMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{WorkbookVersionMapper.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("selectMainBranch".equals(name)) return main;
                    if ("insertBranch".equals(name)) {
                        ((Map<String, Object>) args[0]).put("branchId", 33L);
                        return 1;
                    }
                    if ("selectCommitById".equals(name)) {
                        Map<String, Object> commit = new HashMap<>();
                        commit.put("commitId", String.valueOf(args[0]));
                        commit.put("workbookId", 30L);
                        commit.put("branchId", 33L);
                        commit.put("createdTime", new Date(goodLineage ? 3000L : 1000L - 25L * 24L * 60L * 60L * 1000L));
                        return commit;
                    }
                    if ("selectInitCommitCreatedTime".equals(name)) return new Date(2000L);
                    if ("selectSnapshotByCommitId".equals(name)) return null;
                    if ("selectInitCommit".equals(name)) {
                        Map<String, Object> init = new HashMap<>();
                        init.put("commitId", "init1");
                        init.put("workbookId", 30L);
                        init.put("branchId", 33L);
                        init.put("operationId", goodLineage ? "init:30:1000" : "init-old-uuid");
                        init.put("afterHash", ContentHashUtils.sha256("{}"));
                        return init;
                    }
                    if ("selectNextCommitNo".equals(name)) return 1L;
                    if ("selectCommit".equals(name)) return null;
                    if ("insertCommit".equals(name) || "insertSnapshot".equals(name)
                        || "updateBranchHead".equals(name) || "deleteWorkingState".equals(name)) return 1;
                    return defaultValue(method.getReturnType());
                });
            AiWorkbookMapper workbooks = (AiWorkbookMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{AiWorkbookMapper.class}, (proxy, method, args) -> {
                    if ("updateVersionPointers".equals(method.getName())) {
                        updateCalls++;
                        updatedBranch = (Long) args[2];
                        updatedHead = (String) args[3];
                        return pointerResult;
                    }
                    return defaultValue(method.getReturnType());
                });
            inject(service, "versionMapper", versions);
            inject(service, "workbookMapper", workbooks);
        }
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
        return null;
    }

    public void testExistingMainWithBadLineageIsRejected() {
        Fixture fixture = new Fixture(true, false);
        try {
            fixture.service.initializeWorkbook(fixture.workbook, 1L, "tester");
            fail("旧 main 血缘异常不得被静默接受");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
        }
        assertEquals("拒绝时不得写指针", 0, fixture.updateCalls);
    }

    public void testExistingMainRepairsInitialPointer() {
        Fixture fixture = new Fixture(true, true);
        fixture.service.initializeWorkbook(fixture.workbook, 1L, "tester");
        assertEquals(1, fixture.updateCalls);
        assertEquals(33L, fixture.updatedBranch.longValue());
        assertEquals("c1", fixture.updatedHead);
        assertEquals(33L, fixture.workbook.getCurrentBranchId().longValue());
        assertEquals(1L, fixture.workbook.getVersion().longValue());
        assertEquals(ContentHashUtils.sha256("{}"), fixture.workbook.getContentHash());
    }

    public void testExistingMainWithPointerIsIdempotent() {
        Fixture fixture = new Fixture(true, true);
        fixture.workbook.setCurrentBranchId(33L);
        fixture.workbook.setVersion(1L);
        fixture.service.initializeWorkbook(fixture.workbook, 1L, "tester");
        assertEquals(0, fixture.updateCalls);
        assertEquals(1L, fixture.workbook.getVersion().longValue());
    }

    public void testCreateCommitPointerUpdateZeroRollsBack() {
        Fixture fixture = new Fixture(false, true);
        fixture.pointerResult = 0;
        try {
            fixture.service.initializeWorkbook(fixture.workbook, 1L, "tester");
            fail("updateVersionPointers 0 行必须抛异常回滚");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("版本指针更新失败"));
        }
    }
}
