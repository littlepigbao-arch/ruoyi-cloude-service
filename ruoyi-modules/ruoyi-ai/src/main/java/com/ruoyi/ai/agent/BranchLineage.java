package com.ruoyi.ai.agent;

import com.ruoyi.ai.domain.AiWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Date;
import java.util.Map;

/**
 * 分支血缘只读校验（Phase 1 + A3/A1 可证明血缘，2026-12-08）。
 *
 * 只允许“A3 确定性 init operation_id + A1 init after_hash == workbook.content_hash + 归属一致”的分支被绑定；
 * 时间只用于审计，不再作为接纳依据。只做 SELECT，不初始化、不写指针、不加锁。
 * 错误消息不包含任何旧 id/时间/属主信息。
 */
public final class BranchLineage {
    public static final String MISMATCH =
        "BRANCH_LINEAGE_MISMATCH: 当前工作簿的分支血缘与工作簿不一致，拒绝绑定旧历史";

    private static final Logger LOG = LoggerFactory.getLogger(BranchLineage.class);

    public interface Lookup {
        /** 按 commit_id 原始查询（不能按 workbook 过滤，否则无法区分“不存在”和“属于别的工作簿”）。 */
        Map<String, Object> commitById(String commitId);

        /** 该 branch 的 init commit（commit_no=1 或 message=初始化工作簿）；没有则 null。 */
        Map<String, Object> initCommit(long workbookId, long branchId);

        /** 该 branch 的 init commit 最早创建时间；没有则 null（仅审计用）。 */
        Date initCommitCreatedTime(long workbookId, long branchId);

        /** 按 commit_id 原始查询 snapshot 归属；没有则 null。 */
        Map<String, Object> snapshotByCommit(String commitId);
    }

    private BranchLineage() {
    }

    /** fallback/main 绑定前硬校验：失败抛统一 409 业务错误。 */
    public static void require(AiWorkbook workbook, long userId, Map<String, Object> branch, Lookup lookup) {
        String reason = reason(workbook, branch, lookup);
        if (reason != null) throw new IllegalArgumentException(MISMATCH);
    }

    /** 非空 currentBranchId 路径：只审计，不改行为。 */
    public static void audit(AiWorkbook workbook, long userId, Map<String, Object> branch, Lookup lookup) {
        String reason = reason(workbook, branch, lookup);
        if (reason != null) {
            LOG.warn("[BranchLineage] mismatch (audit-only) workbookId={} userId={} branchId={} headCommitId={} reason={}",
                workbook == null ? null : workbook.getWorkbookId(), userId,
                branch == null ? null : branch.get("branchId"),
                branch == null ? null : branch.get("headCommitId"), reason);
        }
    }

    /** 返回异常原因；null 表示通过。package-private 供离线测试直接覆盖每条规则。 */
    static String reason(AiWorkbook workbook, Map<String, Object> branch, Lookup lookup) {
        if (workbook == null || workbook.getWorkbookId() == null) return "workbook-missing";
        if (workbook.getCreateTime() == null) return "workbook-created-missing";
        if (branch == null) return "branch-missing";
        Object head = branch.get("headCommitId");
        if (head == null || String.valueOf(head).trim().isEmpty()) return "head-commit-missing"; // R8
        Map<String, Object> commit = lookup.commitById(String.valueOf(head));
        if (commit == null) return "head-commit-row-missing"; // R1
        if (!sameId(commit.get("workbookId"), workbook.getWorkbookId())) return "commit-workbook-mismatch"; // R2
        if (!sameId(commit.get("branchId"), branch.get("branchId"))) return "commit-branch-mismatch"; // R3
        Map<String, Object> init = lookup.initCommit(workbook.getWorkbookId(), longValue(branch.get("branchId")));
        if (init == null) return "init-commit-missing";
        if (!sameId(init.get("workbookId"), workbook.getWorkbookId())) return "init-workbook-mismatch";
        if (!sameId(init.get("branchId"), branch.get("branchId"))) return "init-branch-mismatch";
        String expectedMarker = "init:" + workbook.getWorkbookId() + ":" + workbook.getCreateTime().getTime();
        if (!expectedMarker.equals(String.valueOf(init.get("operationId")))) return "init-marker-mismatch"; // A3
        if (!sameText(init.get("afterHash"), workbook.getContentHash())) return "init-content-mismatch"; // A1
        Map<String, Object> snapshot = lookup.snapshotByCommit(String.valueOf(head));
        if (snapshot != null && (!sameId(snapshot.get("workbookId"), workbook.getWorkbookId())
            || !sameText(snapshot.get("commitId"), head))) return "snapshot-mismatch"; // R7
        return null;
    }

    private static boolean sameId(Object value, Object expected) {
        if (value == null || expected == null) return false;
        return String.valueOf(value).equals(String.valueOf(expected));
    }

    private static boolean sameText(Object value, Object expected) {
        return value != null && expected != null && String.valueOf(value).equals(String.valueOf(expected));
    }

    private static Date date(Object value) {
        if (value instanceof Date) return (Date) value;
        if (value instanceof java.time.LocalDateTime) return java.sql.Timestamp.valueOf((java.time.LocalDateTime) value);
        if (value instanceof java.time.OffsetDateTime) return Date.from(((java.time.OffsetDateTime) value).toInstant());
        return null;
    }

    private static long longValue(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : Long.parseLong(String.valueOf(value));
    }
}
