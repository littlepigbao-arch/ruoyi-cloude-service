package com.ruoyi.ai.agent;

import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.util.ContentHashUtils;
import junit.framework.TestCase;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/** A3+A1 可证明血缘离线测试：标记/内容/归属，时间仅审计；旧行无标记 fail-closed。 */
public class BranchLineageTest extends TestCase {
    private static final long WORKBOOK = 30L;
    private static final long DAY_MILLIS = 24L * 60L * 60L * 1000L;
    private static final String MARKER = "init:30:1000";

    private static AiWorkbook workbook() {
        AiWorkbook workbook = new AiWorkbook();
        workbook.setWorkbookId(WORKBOOK);
        workbook.setUserId(1L);
        workbook.setCreateTime(new Date(1000L));
        workbook.setContentHash(ContentHashUtils.sha256("{}"));
        return workbook;
    }

    private static Map<String, Object> branch() {
        Map<String, Object> branch = new HashMap<>();
        branch.put("branchId", 33L);
        branch.put("workbookId", WORKBOOK);
        branch.put("headCommitId", "c1");
        branch.put("createdTime", new Date(2000L));
        return branch;
    }

    private static Map<String, Object> commit() {
        Map<String, Object> commit = new HashMap<>();
        commit.put("commitId", "c1");
        commit.put("workbookId", WORKBOOK);
        commit.put("branchId", 33L);
        commit.put("createdTime", new Date(3000L));
        return commit;
    }

    private static Map<String, Object> init() {
        Map<String, Object> init = new HashMap<>();
        init.put("commitId", "init1");
        init.put("workbookId", WORKBOOK);
        init.put("branchId", 33L);
        init.put("operationId", MARKER);
        init.put("afterHash", ContentHashUtils.sha256("{}"));
        init.put("createdTime", new Date(2000L));
        return init;
    }

    private static final class Lookup implements BranchLineage.Lookup {
        Map<String, Object> commit = commit();
        Map<String, Object> init = init();
        Map<String, Object> snapshot;
        public Map<String, Object> commitById(String commitId) { return commit; }
        public Map<String, Object> initCommit(long workbookId, long branchId) { return init; }
        public Date initCommitCreatedTime(long workbookId, long branchId) { return new Date(2000L); }
        public Map<String, Object> snapshotByCommit(String commitId) { return snapshot; }
    }

    private static String reason(AiWorkbook workbook, Map<String, Object> branch, BranchLineage.Lookup lookup) {
        return BranchLineage.reason(workbook, branch, lookup);
    }

    public void testNormalProofPasses() {
        assertNull(reason(workbook(), branch(), new Lookup()));
    }

    public void testR1HeadCommitMissing() {
        Lookup lookup = new Lookup();
        lookup.commit = null;
        assertEquals("head-commit-row-missing", reason(workbook(), branch(), lookup));
    }

    public void testR2CommitWorkbookMismatch() {
        Lookup lookup = new Lookup();
        lookup.commit.put("workbookId", 31L);
        assertEquals("commit-workbook-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testR3CommitBranchMismatch() {
        Lookup lookup = new Lookup();
        lookup.commit.put("branchId", 44L);
        assertEquals("commit-branch-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testR7SnapshotBelongsElsewhere() {
        Lookup lookup = new Lookup();
        lookup.snapshot = new HashMap<>();
        lookup.snapshot.put("workbookId", 31L);
        lookup.snapshot.put("commitId", "c1");
        assertEquals("snapshot-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testR8BranchWithoutHead() {
        Map<String, Object> branch = branch();
        branch.put("headCommitId", null);
        assertEquals("head-commit-missing", reason(workbook(), branch, new Lookup()));
    }

    public void testRejectMessageHasNoOldIdentifiers() {
        Lookup lookup = new Lookup();
        lookup.init.put("operationId", "init-old-uuid");
        try {
            BranchLineage.require(workbook(), 1L, branch(), lookup);
            fail("old lineage must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals(BranchLineage.MISMATCH, expected.getMessage());
            assertFalse(expected.getMessage().contains("c1"));
            assertFalse(expected.getMessage().contains("33"));
            assertFalse(expected.getMessage().contains("30"));
            assertFalse(expected.getMessage().contains("2026"));
        }
    }

    public void testSixtySecondOldHistoryWithoutMarkerIsRejected() {
        Lookup lookup = new Lookup();
        lookup.init.put("operationId", "init-old-uuid");
        lookup.init.put("createdTime", new Date(1000L - 60_000L));
        assertEquals("init-marker-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testTwentyFiveDayOldHistoryWithoutMarkerIsRejected() {
        Lookup lookup = new Lookup();
        lookup.init.put("operationId", "init-old-uuid");
        lookup.init.put("createdTime", new Date(1000L - 25L * DAY_MILLIS));
        assertEquals("init-marker-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testA3MarkerMismatchRejected() {
        Lookup lookup = new Lookup();
        lookup.init.put("operationId", "init-other-uuid");
        assertEquals("init-marker-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testA1ContentMismatchRejected() {
        Lookup lookup = new Lookup();
        lookup.init.put("afterHash", "different-hash");
        assertEquals("init-content-mismatch", reason(workbook(), branch(), lookup));
    }

    public void testInitCommitMissingRejected() {
        Lookup lookup = new Lookup();
        lookup.init = null;
        assertEquals("init-commit-missing", reason(workbook(), branch(), lookup));
    }

    public void testNonNullCurrentBranchIsAuditOnlyAndUnchanged() {
        Map<String, Object> current = branch();
        current.put("branchId", 7L);
        AgentRunService.ReadOnlyBranchLookup lookup = new AgentRunService.ReadOnlyBranchLookup() {
            public Map<String, Object> byId(long workbook, long branchId, long userId) { return current; }
            public Map<String, Object> main(long workbook, long userId) { throw new AssertionError("非空路径不得查 main"); }
        };
        Lookup lineage = new Lookup();
        lineage.init.put("operationId", "init-other-uuid");
        Map<String, Object> resolved = BranchResolution.resolveBranchFallbackOnNullWithLineage(
            WORKBOOK, 1L, workbookWithCurrent(7L), lookup, lineage);
        assertEquals("非空路径行为不变，只审计", 7L, resolved.get("branchId"));
    }

    public void testNonNullCurrentMissingStaysNullAndDoesNotFallback() {
        AgentRunService.ReadOnlyBranchLookup lookup = new AgentRunService.ReadOnlyBranchLookup() {
            public Map<String, Object> byId(long workbook, long branchId, long userId) { return null; }
            public Map<String, Object> main(long workbook, long userId) { throw new AssertionError("非空路径不得查 main"); }
        };
        assertNull(BranchResolution.resolveBranchFallbackOnNullWithLineage(
            WORKBOOK, 1L, workbookWithCurrent(7L), lookup, new Lookup()));
    }

    private static AiWorkbook workbookWithCurrent(Long branchId) {
        AiWorkbook workbook = workbook();
        workbook.setCurrentBranchId(branchId);
        return workbook;
    }
}
