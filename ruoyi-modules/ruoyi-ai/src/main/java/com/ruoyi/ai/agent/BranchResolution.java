package com.ruoyi.ai.agent;

import com.ruoyi.ai.domain.AiWorkbook;

import java.util.Map;

/**
 * 只读分支解析（2026-12-04/05 新建工作簿 currentBranchId=null 缺陷修复的共用工具）。
 *
 * 两种语义：
 * - {@link #resolveReadOnlyBranch}：非空 currentBranchId 优先，命中即返回；为空**或失效**都兜底 main
 *   （status()/readOnlySnapshot 的语义）。
 * - {@link #resolveBranchFallbackOnNull}：**仅当 currentBranchId 为 null** 才兜底 main；非空时按 id 查，
 *   查不到返回 null 交给调用方按原契约拒绝（workspace/create/版本写入/受控写入 current 的语义）。
 *
 * 纯只读：只通过 {@link Lookup} 查询，不初始化分支、不写 currentBranchId、不加锁。
 */
public final class BranchResolution {
    public interface Lookup {
        Map<String, Object> byId(long workbook, long branchId, long userId);

        Map<String, Object> main(long workbook, long userId);
    }

    private BranchResolution() {
    }

    public static Map<String, Object> resolveReadOnlyBranch(long workbook, long user, Long currentBranchId, Lookup lookup) {
        if (currentBranchId != null) {
            Map<String, Object> current = lookup.byId(workbook, currentBranchId, user);
            if (current != null) return current;
        }
        Map<String, Object> main = lookup.main(workbook, user);
        if (main != null) return main;
        throw new IllegalArgumentException(branchNotInitialized(workbook, currentBranchId));
    }

    public static Map<String, Object> resolveBranchFallbackOnNull(long workbook, long user, Long currentBranchId, Lookup lookup) {
        if (currentBranchId != null) return lookup.byId(workbook, currentBranchId, user);
        Map<String, Object> main = lookup.main(workbook, user);
        if (main != null) return main;
        throw new IllegalArgumentException(branchNotInitialized(workbook, null));
    }

    /**
     * Phase 1 血缘保护：仅 currentBranchId==null 的 fallback 硬校验；非空路径只审计、行为不变。
     * 返回 null 时仍保持原契约（调用方按 branch not found/forbidden 拒绝），不自行兜底 main。
     */
    public static Map<String, Object> resolveBranchFallbackOnNullWithLineage(long workbook, long user, AiWorkbook wb,
                                                                             Lookup lookup, BranchLineage.Lookup lineage) {
        if (wb.getCurrentBranchId() != null) {
            Map<String, Object> current = lookup.byId(workbook, wb.getCurrentBranchId(), user);
            if (current != null) BranchLineage.audit(wb, user, current, lineage);
            return current;
        }
        Map<String, Object> main = lookup.main(workbook, user);
        if (main == null) throw new IllegalArgumentException(branchNotInitialized(workbook, null));
        BranchLineage.require(wb, user, main, lineage);
        return main;
    }

    /**
     * readOnlySnapshot 的语义：非空 current 优先，失效才兜底 main。Phase 1 只在 current 为 null 的
     * fallback 硬校验；非空（即使失效）只审计，避免改变既有只读历史行为。
     */
    public static Map<String, Object> resolveReadOnlyBranchWithLineage(long workbook, long user, Long currentBranchId,
                                                                       AiWorkbook wb, Lookup lookup, BranchLineage.Lookup lineage) {
        if (currentBranchId != null) {
            Map<String, Object> current = lookup.byId(workbook, currentBranchId, user);
            if (current != null) {
                BranchLineage.audit(wb, user, current, lineage);
                return current;
            }
        }
        Map<String, Object> main = lookup.main(workbook, user);
        if (main == null) throw new IllegalArgumentException(branchNotInitialized(workbook, currentBranchId));
        if (currentBranchId == null) BranchLineage.require(wb, user, main, lineage);
        else BranchLineage.audit(wb, user, main, lineage);
        return main;
    }

    public static long branchId(Map<String, Object> branch, long workbook) {
        if (branch == null) throw new IllegalArgumentException(branchNotInitialized(workbook, null));
        Object value = branch.get("branchId");
        if (!(value instanceof Number)) {
            throw new IllegalArgumentException("BRANCH_NOT_INITIALIZED: 分支记录缺少 branchId（workbookId=" + workbook + "）");
        }
        return ((Number) value).longValue();
    }

    public static boolean requestedBranchMatches(Map<String, Object> resolved, long requested, long workbook) {
        return resolved != null && branchId(resolved, workbook) == requested;
    }

    public static String branchNotInitialized(long workbook, Long currentBranchId) {
        return "BRANCH_NOT_INITIALIZED: 工作簿没有可用分支（workbookId=" + workbook
            + ", currentBranchId=" + (currentBranchId == null ? "null" : String.valueOf(currentBranchId))
            + "，且未找到 main 分支）";
    }
}
