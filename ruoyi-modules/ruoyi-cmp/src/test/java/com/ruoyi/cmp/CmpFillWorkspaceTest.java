package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpFillOperationMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpFillCoverageService;
import com.ruoyi.cmp.service.CmpFillSaveService;
import com.ruoyi.cmp.service.CmpFillWorkspaceService;
import com.ruoyi.cmp.service.CmpFillWorkspaceWriter;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.List;

/**
 * 填充工作台（TASK-CMP-FILL-WORKSPACE-07 FW03/FW04）回归。
 *
 * <p>覆盖：目标目录 63 项、覆盖对账、大类/小类共享、清除语义、版本冲突、
 * operationId 幂等、结果身份漂移整批中止、旧 v2 数据可读与 stale 不计入覆盖。</p>
 *
 * @author ruoyi
 */
public class CmpFillWorkspaceTest extends TestCase
{
    private FakeCmpPropertyValueMapper valueMapper;
    private FakeCmpFillOperationMapper operationMapper;
    private CmpFillWorkspaceService workspaceService;
    private CmpFillSaveService saveService;
    private CmpFillCoverageService coverageService;
    private CmpRequirementCatalog catalog;
    private String manifestSha;

    private static final String DOC = Fixtures.DOCUMENT_ID;
    private static final String GROUP = "CMP-G08";      // A.7，原表无叶子
    private static final String LEAF = "CMP-REQ-0001";      // 小类：只作说明/历史，不可写
    private static final String GROUP2 = "CMP-G05";     // A.5
    private static final String GROUP3 = "CMP-G06";     // A.5（第二个）
    private static final String DONE = com.ruoyi.cmp.domain.CmpFillOperation.STATE_DONE;

    @Override
    protected void setUp()
    {
        FakeCmpDocumentMapper documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        FakeObjectStorage storage = new FakeObjectStorage();
        valueMapper = new FakeCmpPropertyValueMapper();
        operationMapper = new FakeCmpFillOperationMapper();

        byte[] structureBytes = Fixtures.structureBytes();
        ObjectNode manifest = Fixtures.manifest(structureBytes, CmpIds.sha256Hex(structureBytes));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        manifestSha = CmpIds.sha256Hex(manifestBytes);
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);
        documentMapper.insert(Fixtures.storedDocument());

        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        catalog = new CmpRequirementCatalog();
        coverageService = new CmpFillCoverageService(catalog);
        CmpFillWorkspaceWriter writer = new CmpFillWorkspaceWriter(documentMapper, parseJobMapper,
                valueMapper, coverageService, operationMapper);
        workspaceService = new CmpFillWorkspaceService(resultService, catalog, valueMapper, coverageService);
        saveService = new CmpFillSaveService(resultService, catalog, valueMapper, coverageService,
                writer, operationMapper);
    }

    // ------------------------------------------------------------------ 工具

    private ObjectNode identity()
    {
        ObjectNode identity = CanonicalJson.obj();
        identity.put("cmpJobId", Fixtures.JOB_ID);
        identity.put("jobId", Fixtures.JOB_ID);
        identity.put("attemptNo", Fixtures.ATTEMPT_NO);
        identity.put("manifestSha256", manifestSha);
        return identity;
    }

    private ObjectNode saveRequest(String operationId, ObjectNode... targets)
    {
        ObjectNode request = CanonicalJson.obj();
        request.put("operationId", operationId);
        request.set("resultIdentity", identity());
        com.fasterxml.jackson.databind.node.ArrayNode arr = request.putArray("targets");
        for (ObjectNode target : targets)
        {
            arr.add(target);
        }
        return request;
    }

    private ObjectNode setTarget(String propertyId, Integer expectedVersion, boolean shared, String... sectionIds)
    {
        ObjectNode target = CanonicalJson.obj();
        target.put("propertyId", propertyId);
        target.put("action", "SET");
        com.fasterxml.jackson.databind.node.ArrayNode arr = target.putArray("sectionIds");
        for (String sid : sectionIds)
        {
            arr.add(sid);
        }
        target.put("includeDescendants", true);
        if (expectedVersion == null)
        {
            target.putNull("expectedVersion");
        }
        else
        {
            target.put("expectedVersion", expectedVersion);
        }
        target.put("sharedReferences", shared);
        return target;
    }

    private ObjectNode clearTarget(String propertyId, Integer expectedVersion)
    {
        ObjectNode target = CanonicalJson.obj();
        target.put("propertyId", propertyId);
        target.put("action", "CLEAR");
        if (expectedVersion == null)
        {
            target.putNull("expectedVersion");
        }
        else
        {
            target.put("expectedVersion", expectedVersion);
        }
        target.put("reason", "原文不属于该条目");
        return target;
    }

    private JsonNode itemOf(ObjectNode response, String propertyId)
    {
        for (JsonNode item : response.path("items"))
        {
            if (propertyId.equals(item.path("propertyId").asText()))
            {
                return item;
            }
        }
        throw new AssertionError("响应缺少目标 " + propertyId);
    }

    private ObjectNode coverage() throws CmpException
    {
        return (ObjectNode) workspaceService.workspace(DOC).path("coverage");
    }

    private static void assertBalanced(ObjectNode coverage)
    {
        int total = coverage.path("totalBlocks").asInt();
        int linked = coverage.path("linkedBlocks").asInt();
        int unlinked = coverage.path("unlinkedBlocks").asInt();
        assertEquals("已覆盖+未覆盖必须等于总量", total, linked + unlinked);
        assertEquals("unlinkedBlockIds 必须与计数同数",
                unlinked, coverage.path("unlinkedBlockIds").size());
        assertEquals("unassignedBlockIds 必须与计数同数",
                coverage.path("unassignedBlocks").asInt(), coverage.path("unassignedBlockIds").size());
        int shared = coverage.path("sharedBlocks").asInt();
        int multi = 0;
        for (JsonNode owners : coverage.path("owners"))
        {
            if (owners.size() >= 2)
            {
                multi++;
            }
        }
        assertEquals("sharedBlocks 必须等于 owners 中多目标块数", shared, multi);
        assertTrue("shared 不得超过 linked", shared <= linked);
    }

    // ------------------------------------------------------------------ 目标目录

    public void testCatalogExposesNineWritableGroupTargets() throws CmpException
    {
        // V1.1：可写目标 = 9 个 A. 大类；小类只用于归类说明与历史回查
        assertEquals(9, catalog.fillTargets().size());
        for (JsonNode target : catalog.fillTargets())
        {
            assertEquals(CmpRequirementCatalog.TARGET_KIND_GROUP, target.path("targetKind").asText());
            assertTrue(target.path("propertyId").asText().startsWith("CMP-G"));
        }
        assertEquals(9, catalog.writableTargetIds().size());
        // 目录仍保留 9+54 全量（说明/历史入口）
        assertEquals(63, catalog.allTargets().size());
        // 大类快照带 sourceCode 与目标类型，不丢分组信息
        ObjectNode snapshot = catalog.fillTargetSnapshot(GROUP);
        assertEquals(CmpRequirementCatalog.TARGET_KIND_GROUP, snapshot.path("targetKind").asText());
        assertEquals("A.7", snapshot.path("sourceCode").asText());
        // 叶子仍走原条目语义（历史回查），但**不是**写入目标
        assertNotNull(catalog.find(LEAF));
        assertNull("大类不得混进叶子查找", catalog.find(GROUP));
        assertNull("小类不是可写目标", catalog.fillTarget(LEAF));
        try
        {
            catalog.requireWritableFillTarget(LEAF);
            fail("小类写入必须被拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(422, e.getHttpStatus());
            assertEquals(CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, e.getErrorCode());
        }
    }

    // ------------------------------------------------------------------ 覆盖

    public void testWorkspaceCoverageStartsEmptyAndBalanced() throws Exception
    {
        ObjectNode workspace = workspaceService.workspace(DOC);
        assertEquals("cmp-fill-workspace-v2", workspace.path("contractVersion").asText());
        assertEquals(9, workspace.path("formalTree").size());
        assertEquals(9, workspace.path("targets").size());
        assertTrue("targets 必须是扁平索引（不带 children）",
                workspace.path("targets").path(GROUP).path("children").isMissingNode());
        ObjectNode coverage = (ObjectNode) workspace.path("coverage");
        assertEquals("分母=4 个实块（B1/B2/B3 文本表格 + B4 图片带 assetId）",
                4, coverage.path("totalBlocks").asInt());
        assertEquals(0, coverage.path("linkedBlocks").asInt());
        assertEquals(4, coverage.path("unlinkedBlocks").asInt());
        assertEquals(0, coverage.path("unassignedBlocks").asInt());
        assertBalanced(coverage);
        // 未关联目标 versionNo=null 且 selection=null
        JsonNode node = workspace.path("targets").path(GROUP);
        assertTrue(node.path("versionNo").isNull());
        assertTrue(node.path("selection").isNull());
    }

    public void testGroupTargetSetCoversSubtreeAndCountsDedupBlocks() throws Exception
    {
        ObjectNode response = saveService.save(DOC, saveRequest("op-g1", setTarget(GROUP, null, false, "S1")));
        JsonNode item = itemOf(response, GROUP);
        assertEquals("SAVED", item.path("status").asText());
        assertEquals(1, item.path("versionNo").asInt());
        assertEquals("S1 子树 4 块（B2 在 S1/S2 都出现，去重后仍 4）", 4, item.path("itemCount").asInt());

        ObjectNode coverage = coverage();
        assertEquals(4, coverage.path("linkedBlocks").asInt());
        assertEquals(0, coverage.path("unlinkedBlocks").asInt());
        assertBalanced(coverage);
        // 大类关联后：小类仍是"归类说明"节点，不进 targets，也不因大类而变成已保存
        ObjectNode workspace = workspaceService.workspace(DOC);
        assertTrue("小类不得出现在可写目标索引", workspace.path("targets").path(LEAF).isMissingNode());
        JsonNode leaf = leafNodeOf(workspace, LEAF);
        assertTrue("叶子不得因大类关联而变成已保存", leaf.path("versionNo").isNull());
        assertEquals("小类节点必须标记为不可填充", false, leaf.path("fillable").asBoolean(true));
    }

    public void testCrossTargetShareNeedsDeclarationAndRecordsOwners() throws Exception
    {
        saveService.save(DOC, saveRequest("op-s1", setTarget(GROUP, null, false, "S1")));

        // 未声明共享：占用冲突，整项失败且不写版本
        ObjectNode denied = saveService.save(DOC, saveRequest("op-s2", setTarget(GROUP2, null, false, "S1")));
        JsonNode deniedItem = itemOf(denied, GROUP2);
        assertEquals("FAILED", deniedItem.path("status").asText());
        assertEquals("CONTENT_ALREADY_ASSIGNED", deniedItem.path("errorCode").asText());
        assertEquals("失败项不得消耗版本", 0, valueMapper.selectMaxVersion(DOC, GROUP2).intValue());

        // 声明共享：保存成功，记录共享块
        ObjectNode allowed = saveService.save(DOC, saveRequest("op-s3", setTarget(GROUP2, null, true, "S1")));
        JsonNode allowedItem = itemOf(allowed, GROUP2);
        assertEquals("SAVED", allowedItem.path("status").asText());
        assertEquals("共享块数应为 4", 4, allowedItem.path("sharedBlockIds").size());

        ObjectNode coverage = coverage();
        assertBalanced(coverage);
        assertEquals("所有已关联块都被两个目标共享", 4, coverage.path("sharedBlocks").asInt());
        assertEquals("覆盖计数仍按块计 1", 4, coverage.path("linkedBlocks").asInt());
        JsonNode owners = coverage.path("owners").path("B1");
        assertEquals(2, owners.size());
    }

    /**
     * 批内争用：同一批两个目标引用同一块。
     * 未声明共享 → 后来者失败（先到先得），不得双双写入；
     * 双方都声明共享 → 都成功，且 owners 出现两个目标。
     */
    public void testIntraBatchConflictIsRejectedUnlessBothDeclareShare() throws Exception
    {
        ObjectNode denied = saveService.save(DOC, saveRequest("op-b1",
                setTarget(GROUP, null, false, "S1"),
                setTarget(GROUP2, null, false, "S1")));
        assertEquals("SAVED", itemOf(denied, GROUP).path("status").asText());
        JsonNode leafItem = itemOf(denied, GROUP2);
        assertEquals("FAILED", leafItem.path("status").asText());
        assertEquals("CONTENT_ALREADY_ASSIGNED", leafItem.path("errorCode").asText());
        assertEquals("争用失败项不得写版本", 0, valueMapper.selectMaxVersion(DOC, GROUP2).intValue());

        // 双方声明共享：都成功
        ObjectNode allowed = saveService.save(DOC, saveRequest("op-b2",
                setTarget(GROUP, 1, true, "S1"),
                setTarget(GROUP2, null, true, "S1")));
        // 大类内容未变 → UNCHANGED（不写新版本）；叶子新建 → SAVED
        assertEquals("UNCHANGED", itemOf(allowed, GROUP).path("status").asText());
        assertEquals("SAVED", itemOf(allowed, GROUP2).path("status").asText());
        assertEquals("共享块应为 4", 4, itemOf(allowed, GROUP2).path("sharedBlockIds").size());
        ObjectNode coverage = coverage();
        assertBalanced(coverage);
        assertEquals("共享块计入 linked 且不重复计数", 4, coverage.path("linkedBlocks").asInt());
        assertEquals(4, coverage.path("sharedBlocks").asInt());
    }

    public void testClearReleasesBlocksAndIsIdempotent() throws Exception
    {
        saveService.save(DOC, saveRequest("op-c1", setTarget(GROUP, null, false, "S1")));
        assertEquals(4, coverage().path("linkedBlocks").asInt());

        ObjectNode cleared = saveService.save(DOC, saveRequest("op-c2", clearTarget(GROUP, 1)));
        JsonNode item = itemOf(cleared, GROUP);
        assertEquals("SAVED", item.path("status").asText());
        assertEquals(2, item.path("versionNo").asInt());
        assertTrue(item.path("cleared").asBoolean());

        ObjectNode coverage = coverage();
        assertEquals("清除后占用立即释放", 0, coverage.path("linkedBlocks").asInt());
        assertEquals(4, coverage.path("unlinkedBlocks").asInt());
        assertBalanced(coverage);

        // 再次清除：幂等，不写新版本
        ObjectNode again = saveService.save(DOC, saveRequest("op-c3", clearTarget(GROUP, 2)));
        JsonNode againItem = itemOf(again, GROUP);
        assertEquals("UNCHANGED", againItem.path("status").asText());
        assertEquals(2, againItem.path("versionNo").asInt());

        // 刷新后不复活
        JsonNode node = workspaceService.workspace(DOC).path("targets").path(GROUP);
        assertEquals(2, node.path("versionNo").asInt());
        assertTrue(node.path("cleared").asBoolean());
        assertTrue(node.path("selection").isNull());
    }

    // ------------------------------------------------------------------ 幂等与版本

    public void testSameOperationIdDoesNotProduceNewVersion() throws Exception
    {
        ObjectNode request = saveRequest("op-idem", setTarget(GROUP, null, false, "S1"));
        ObjectNode first = saveService.save(DOC, request);

        // 重复提交同一 operationId（模拟双击/响应丢失后重发）
        ObjectNode second = saveService.save(DOC, request);
        assertEquals("重放必须返回同一份回执（语义等价，不受键序影响）",
                CanonicalJson.canonical(first.path("items")), CanonicalJson.canonical(second.path("items")));
        assertTrue("重放需标记 replayed", second.path("replayed").asBoolean());
        assertEquals("不得产生新版本", 1, valueMapper.selectMaxVersion(DOC, GROUP).intValue());
        assertEquals("只应有一行", 1, valueMapper.count());
    }

    public void testOperationIdReuseWithDifferentBodyIsRejected() throws Exception
    {
        saveService.save(DOC, saveRequest("op-reuse", setTarget(GROUP, null, false, "S1")));
        try
        {
            saveService.save(DOC, saveRequest("op-reuse", setTarget(GROUP2, null, false, "S2")));
            fail("同一 operationId 不同请求必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals("OPERATION_ID_REUSED", e.getErrorCode());
        }
        assertEquals("拒绝后不得写入第二行", 1, valueMapper.count());
    }

    /**
     * RUNNING 超时兜底：进程崩溃留下的"进行中"登记不得永久锁死同一 operationId。
     * 超时后本次调用明确报 OPERATION_STALE_RETRY 并撤销登记，再次调用即正常执行。
     */
    public void testStaleRunningOperationDoesNotLockForever() throws Exception
    {
        com.ruoyi.cmp.domain.CmpFillOperation stuck = new com.ruoyi.cmp.domain.CmpFillOperation();
        stuck.setOperationId("op-stuck");
        stuck.setDocumentId(DOC);
        ObjectNode request = saveRequest("op-stuck", setTarget(GROUP, null, false, "S1"));
        // 摘要必须与本次请求一致：不同摘要按契约应判 OPERATION_ID_REUSED（防伪造重放）
        stuck.setRequestSha256(CanonicalJson.canonicalJsonSha256(request));
        stuck.setClaimToken("claim-stuck");
        stuck.setState(com.ruoyi.cmp.domain.CmpFillOperation.STATE_RUNNING);
        stuck.setCreatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        stuck.setUpdatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        operationMapper.insertIfAbsent(stuck);

        try
        {
            saveService.save(DOC, request);
            fail("过期 RUNNING 应明确提示重新开始");
        }
        catch (CmpException e)
        {
            assertEquals("OPERATION_STALE_RETRY", e.getErrorCode());
        }
        assertEquals("必须撤销卡住的登记", 0, operationMapper.count());

        // 同一 operationId 重试即正常执行（可收敛）
        ObjectNode retried = saveService.save(DOC, request);
        assertEquals("SAVED", itemOf(retried, GROUP).path("status").asText());
        assertEquals(1, valueMapper.selectMaxVersion(DOC, GROUP).intValue());
    }

    /**
     * 复核 BLOCKED 第 2 条：已结算（DONE）的回执即使已过 10 分钟也必须**原样回放**，
     * 绝不能被"RUNNING 超时"分支删除（AC18/AC19）。
     */
    public void testCompletedOperationNeverExpires() throws Exception
    {
        ObjectNode request = saveRequest("op-done-old", setTarget(GROUP, null, false, "S1"));
        ObjectNode first = saveService.save(DOC, request);
        assertEquals("SAVED", itemOf(first, GROUP).path("status").asText());

        // 把完成时间挪到 11 分钟前（超过 10 分钟阈值）
        operationMapper.ageOperation("op-done-old", 11L * 60L * 1000L);

        ObjectNode replay = saveService.save(DOC, request);
        assertTrue("已完成操作必须回放，不得报超时", replay.path("replayed").asBoolean());
        assertNull("不得出现中止信息", replay.path("aborted").isNull() ? null : replay.path("aborted"));
        assertEquals("回执必须与首次一致（语义等价）",
                CanonicalJson.canonical(first.path("items")), CanonicalJson.canonical(replay.path("items")));
        assertEquals("已完成操作不得被删除", 1, operationMapper.count());
        assertEquals("不得产生新版本", 1, valueMapper.selectMaxVersion(DOC, GROUP).intValue());
        // 回查仍可取到已存回执
        ObjectNode queried = saveService.operation(DOC, "op-done-old");
        assertEquals("DONE", queried.path("state").asText());
    }

    /**
     * 复核 BLOCKED 第 3 条前半：同一批里前一项因版本冲突失败，**不得**继续占住块，
     * 后续可保存项必须照常保存（改前会误报 CONTENT_ALREADY_ASSIGNED）。
     */
    public void testConflictedItemDoesNotBlockLaterItemInSameBatch() throws Exception
    {
        // 场景（复核 BLOCKED 第 3 条前半）：块 S3（B4）初始空闲；
        // 前一项因 expectedVersion 不符（无任何保存行却给了 5）失败，后一项要写同一块。
        ObjectNode batch = saveService.save(DOC, saveRequest("op-mixed-blocks",
                setTarget(GROUP2, 5, false, "S3"),                    // 版本冲突，且不该占块
                setTarget(GROUP3, null, false, "S3")));      // 同一空闲块，应可保存
        assertEquals("CONFLICT", itemOf(batch, GROUP2).path("status").asText());
        JsonNode later = itemOf(batch, GROUP3);
        assertEquals("前项冲突不得占用块，后项必须可保存", "SAVED", later.path("status").asText());
        assertEquals(1, valueMapper.selectMaxVersion(DOC, GROUP3).intValue());
        assertEquals("冲突项不得写入", 0, valueMapper.selectMaxVersion(DOC, GROUP2).intValue());
    }

    /**
     * 复核 BLOCKED 第 3 条（第二批）：同一批先 CLEAR 原目标、再把同一块 SET 给另一目标。
     * 清除成功后该块必须**立即释放**，后项不得因"批首占用快照"被误拒。
     */
    public void testClearInSameBatchReleasesBlocksForLaterSet() throws Exception
    {
        // 先把 S3（B4）给 LEAF
        saveService.save(DOC, saveRequest("op-clear-pre", setTarget(GROUP2, null, false, "S3")));
        assertEquals(1, valueMapper.selectMaxVersion(DOC, GROUP2).intValue());

        ObjectNode batch = saveService.save(DOC, saveRequest("op-clear-then-set",
                clearTarget(GROUP2, 1),                                 // 清除 → 释放 B4
                setTarget(GROUP3, null, false, "S3")));        // 同一块改给另一目标
        assertEquals("SAVED", itemOf(batch, GROUP2).path("status").asText());
        assertTrue(itemOf(batch, GROUP2).path("cleared").asBoolean());
        JsonNode later = itemOf(batch, GROUP3);
        assertEquals("清除后同批可写入该块", "SAVED", later.path("status").asText());
        assertEquals(1, valueMapper.selectMaxVersion(DOC, GROUP3).intValue());
        // 清除仍生效：LEAF 的块已释放，B4 现在由 CMP-REQ-0002 占用 → 已关联只有 1 块
        ObjectNode coverage = coverage();
        assertEquals(1, coverage.path("linkedBlocks").asInt());
        assertEquals(3, coverage.path("unlinkedBlocks").asInt());
        assertBalanced(coverage);
        JsonNode owners = coverage.path("owners").path("B4");
        assertEquals(1, owners.size());
        assertEquals(GROUP3, owners.get(0).path("propertyId").asText());
    }

    /**
     * 复核 BLOCKED 第 2 条（第二批）：DONE 但回执 JSON 损坏时，不得删除登记、不得重跑，
     * 只能明确回"结果待核对"（OPERATION_RECEIPT_CORRUPT）。
     */
    public void testCorruptDoneReceiptIsKeptAndReported() throws Exception
    {
        ObjectNode request = saveRequest("op-corrupt", setTarget(GROUP, null, false, "S1"));
        saveService.save(DOC, request);
        assertEquals(DONE, operationMapper.selectByOperationId("op-corrupt").getState());

        // 篡改为损坏回执 + 11 分钟前
        operationMapper.corruptResult("op-corrupt", "{not-json");
        operationMapper.ageOperation("op-corrupt", 11L * 60L * 1000L);

        ObjectNode resp = saveService.save(DOC, request);
        assertEquals("不得声称已提交", false, resp.path("committed").asBoolean());
        assertEquals("OPERATION_RECEIPT_CORRUPT", resp.path("aborted").path("errorCode").asText());
        assertEquals("UNKNOWN", itemOf(resp, GROUP).path("status").asText());
        assertNotNull("已结算登记绝不能被删除", operationMapper.selectByOperationId("op-corrupt"));
        assertEquals("不得重跑写入新版本", 1, valueMapper.selectMaxVersion(DOC, GROUP).intValue());
    }

    /** 反向对照：两项都未声明共享且确实都写入时，后者必须被拒（先到先得仍生效）。 */
    public void testTwoWritersOfFreeBlockStillRejectSecond() throws Exception
    {
        ObjectNode batch = saveService.save(DOC, saveRequest("op-two-free",
                setTarget(GROUP, null, false, "S3"),     // S3 的块（B4）当前空闲
                setTarget(GROUP2, null, false, "S3")));
        assertEquals("SAVED", itemOf(batch, GROUP).path("status").asText());
        JsonNode leaf = itemOf(batch, GROUP2);
        assertEquals("FAILED", leaf.path("status").asText());
        assertEquals("CONTENT_ALREADY_ASSIGNED", leaf.path("errorCode").asText());
        assertEquals(0, valueMapper.selectMaxVersion(DOC, GROUP2).intValue());
    }

    public void testStaleExpectedVersionConflicts() throws Exception
    {
        saveService.save(DOC, saveRequest("op-v1", setTarget(GROUP, null, false, "S1")));

        ObjectNode stale = saveService.save(DOC, saveRequest("op-v2", setTarget(GROUP, 0, false, "S2")));
        JsonNode item = itemOf(stale, GROUP);
        assertEquals("CONFLICT", item.path("status").asText());
        assertEquals("FILL_VERSION_CONFLICT", item.path("errorCode").asText());
        assertEquals(1, item.path("currentVersion").asInt());

        // 已有值但未给 expectedVersion：不得盲写
        ObjectNode blind = saveService.save(DOC, saveRequest("op-v3", setTarget(GROUP, null, false, "S3")));
        assertEquals("CONFLICT", itemOf(blind, GROUP).path("status").asText());

        // 带上正确版本：正常更新
        ObjectNode ok = saveService.save(DOC, saveRequest("op-v4", setTarget(GROUP, 1, false, "S3")));
        assertEquals("SAVED", itemOf(ok, GROUP).path("status").asText());
        assertEquals(2, valueMapper.selectMaxVersion(DOC, GROUP).intValue());
    }

    public void testSameContentRetryIsUnchanged() throws Exception
    {
        saveService.save(DOC, saveRequest("op-u1", setTarget(GROUP, null, false, "S1")));
        // 换 operationId、内容相同 → UNCHANGED，不写新版本
        ObjectNode again = saveService.save(DOC, saveRequest("op-u2", setTarget(GROUP, 1, false, "S1")));
        JsonNode item = itemOf(again, GROUP);
        assertEquals("UNCHANGED", item.path("status").asText());
        assertEquals(1, item.path("versionNo").asInt());
        assertEquals(1, valueMapper.count());
    }

    public void testIdentityDriftAbortsWholeBatchWithoutWrites() throws Exception
    {
        ObjectNode request = saveRequest("op-drift", setTarget(GROUP, null, false, "S1"));
        request.path("resultIdentity");   // 保持结构
        ((ObjectNode) request.path("resultIdentity")).put("manifestSha256", "f".concat(manifestSha.substring(1)));

        ObjectNode response = saveService.save(DOC, request);
        assertEquals("整批中止不得声称已提交", false, response.path("committed").asBoolean());
        assertEquals("RESULT_VERSION_CONFLICT", response.path("aborted").path("errorCode").asText());
        assertEquals("UNKNOWN", itemOf(response, GROUP).path("status").asText());
        assertEquals("中止后不得有任何写入", 0, valueMapper.count());
        assertEquals("中止后撤销登记，便于重试收敛", 0, operationMapper.count());
    }

    public void testPartialFailureKeepsSuccessfulItemsAndSummaryConsistent() throws Exception
    {
        ObjectNode request = saveRequest("op-mix",
                setTarget(GROUP, null, false, "S1"),
                setTarget("CMP-REQ-9999", null, false, "S1"),
                setTarget(GROUP2, null, false, "S9"));
        ObjectNode response = saveService.save(DOC, request);
        assertEquals("SAVED", itemOf(response, GROUP).path("status").asText());
        assertEquals("FAILED", itemOf(response, "CMP-REQ-9999").path("status").asText());
        assertEquals("REQUIREMENT_UNKNOWN", itemOf(response, "CMP-REQ-9999").path("errorCode").asText());
        assertEquals("FAILED", itemOf(response, GROUP2).path("status").asText());
        assertEquals("UNKNOWN_SECTION", itemOf(response, GROUP2).path("errorCode").asText());

        JsonNode summary = response.path("summary");
        assertEquals(1, summary.path("SAVED").asInt());
        assertEquals(2, summary.path("FAILED").asInt());
        assertEquals(0, summary.path("CONFLICT").asInt());
    }

    /**
     * 覆盖分母口径（直接单测，不依赖夹具结构）：
     * 未归属块（sectionId=null）单列且**不进分母**；图片无 assetId 不算有效块；
     * 页眉页脚不产生正文块（解析阶段已排除，这里以"不存在该类型"体现）。
     */
    public void testCoverageDenominatorExcludesUnassignedAndBrokenImages() throws Exception
    {
        ObjectNode structure = CanonicalJson.obj();
        com.fasterxml.jackson.databind.node.ArrayNode blocks = structure.putArray("blocks");
        blocks.addObject().put("blockId", "B1").put("sectionId", "S1").put("type", "text").put("order", 0);
        blocks.addObject().put("blockId", "B2").put("sectionId", "S1").put("type", "table").put("order", 1);
        ObjectNode imageOk = blocks.addObject();
        imageOk.put("blockId", "B3").put("sectionId", "S1").put("type", "image").put("order", 2).put("assetId", "IM1");
        ObjectNode imageBroken = blocks.addObject();
        imageBroken.put("blockId", "B4").put("sectionId", "S1").put("type", "image").put("order", 3);  // 无 assetId
        ObjectNode orphan = blocks.addObject();
        orphan.put("blockId", "B5").putNull("sectionId");
        orphan.put("type", "text");
        orphan.put("order", 4);

        CmpFillCoverageService.Coverage coverage =
                coverageService.compute(structure, java.util.Collections.<CmpPropertyValue>emptyList(),
                        identityOf());
        ObjectNode json = coverage.toJson();
        assertEquals("分母只含 3 个有效块（文本/表格/带 assetId 的图片）",
                3, json.path("totalBlocks").asInt());
        assertEquals("未归属块单列", 1, json.path("unassignedBlocks").asInt());
        assertEquals("B5", json.path("unassignedBlockIds").get(0).asText());
        assertEquals("无效图片不计入分母", 3, json.path("unlinkedBlockIds").size());
        assertBalanced(json);
    }

    /** 在 formalTree 的 children 中按 propertyId 找小类节点（V1.1：小类不在 targets 索引）。 */
    private static JsonNode leafNodeOf(ObjectNode workspace, String propertyId)
    {
        for (JsonNode group : workspace.path("formalTree"))
        {
            for (JsonNode child : group.path("children"))
            {
                if (propertyId.equals(child.path("propertyId").asText()))
                {
                    return child;
                }
            }
        }
        throw new AssertionError("formalTree 缺少小类节点 " + propertyId);
    }

    private com.ruoyi.cmp.dto.ResultIdentity identityOf()
    {
        com.ruoyi.cmp.dto.ResultIdentity identity = new com.ruoyi.cmp.dto.ResultIdentity();
        identity.setJobId(Fixtures.JOB_ID);
        identity.setAttemptNo(Fixtures.ATTEMPT_NO);
        identity.setManifestSha256(manifestSha);
        return identity;
    }

    /**
     * 复核 BLOCKED 第四轮：正式值写入与回执持久化必须**同一事务**。
     *
     * <p>本用例做两件事：</p>
     * <ol>
     *   <li><b>结构守卫</b>（真正防回归）：`CmpFillSaveService` 不得再出现 `finish(` 调用——
     *       回执只能由 `CmpFillWorkspaceWriter` 在事务方法内写；否则又会形成"值已提交、回执失败"的窗口。</li>
     *   <li><b>行为</b>：回执持久化失败时不得返回成功，且登记被清理使同一 operationId 可重试。</li>
     * </ol>
     * <p>注意：替身 Mapper 没有真实事务，正式值的回滚无法在单测中体现（生产由
     * `@Transactional` 保证同进同退）；这里显式声明该限制，不假装验证了回滚。</p>
     */
    public void testReceiptPersistenceIsInsideWriterTransaction() throws Exception
    {
        String saveSrc = readSource("src/main/java/com/ruoyi/cmp/service/CmpFillSaveService.java");
        String writerSrc = readSource("src/main/java/com/ruoyi/cmp/service/CmpFillWorkspaceWriter.java");
        assertFalse("回执持久化不得留在 SaveService（事务之外）", saveSrc.contains("operationMapper.finish("));
        assertTrue("回执必须在 writer 事务方法内持久化", writerSrc.contains("operationMapper.finish("));

        List<CmpPropertyValue> before = valueMapper.snapshot();   // 模拟事务回滚的基线
        operationMapper.setFailFinish(true);
        try
        {
            saveService.save(DOC, saveRequest("op-finish-fail", setTarget(GROUP, null, false, "S1")));
            fail("回执持久化失败必须抛出，不得返回成功");
        }
        catch (RuntimeException expected)
        {
            assertTrue(expected.getMessage() != null);
        }
        finally
        {
            operationMapper.setFailFinish(false);
            // 生产由 @Transactional 保证：回执写失败 → 正式值一并回滚。替身无事务，这里显式还原。
            valueMapper.restore(before);
        }
        assertEquals("失败后必须撤销登记，允许同一 ID 重试", 0, operationMapper.count());

        // 同一 operationId 可重试并成功（真实环境下上一次事务已整体回滚）
        ObjectNode retried = saveService.save(DOC, saveRequest("op-finish-fail",
                setTarget(GROUP, null, false, "S1")));
        assertEquals("SAVED", itemOf(retried, GROUP).path("status").asText());
        assertEquals("DONE", operationMapper.selectByOperationId("op-finish-fail").getState());
    }

    /**
     * 复核 BLOCKED 第五轮：结算 UPDATE 影响 0 行（登记已被并发删除）时，
     * **不得**返回 committed=true —— 必须抛异常让事务回滚，正式值一并撤销。
     */
    public void testSettledRowsMustBeExactlyOne() throws Exception
    {
        List<CmpPropertyValue> before = valueMapper.snapshot();   // 模拟事务回滚基线
        operationMapper.setDropBeforeFinish(true);
        try
        {
            saveService.save(DOC, saveRequest("op-lost-reg", setTarget(GROUP, null, false, "S1")));
            fail("结算未命中登记时必须失败，不得返回成功");
        }
        catch (RuntimeException expected)
        {
            assertTrue("应说明影响行数", String.valueOf(expected.getMessage()).contains("影响行数"));
        }
        finally
        {
            operationMapper.setDropBeforeFinish(false);
            valueMapper.restore(before);
        }
        assertEquals("不得留下正式值", 0, valueMapper.count());
        assertEquals("登记不得残留", 0, operationMapper.count());
    }

    /**
     * 复核 BLOCKED 第五轮：超时清理遇到"并发已结算"时不得删除、也不得报 STALE_RETRY，
     * 必须重新读取后回放已存回执。
     */
    public void testConcurrentSettleDuringStaleCleanupReplays() throws Exception
    {
        ObjectNode request = saveRequest("op-race", setTarget(GROUP, null, false, "S1"));
        com.ruoyi.cmp.domain.CmpFillOperation stuck = new com.ruoyi.cmp.domain.CmpFillOperation();
        stuck.setOperationId("op-race");
        stuck.setDocumentId(DOC);
        stuck.setRequestSha256(CanonicalJson.canonicalJsonSha256(request));
        stuck.setClaimToken("claim-stuck");
        stuck.setState(com.ruoyi.cmp.domain.CmpFillOperation.STATE_RUNNING);
        stuck.setCreatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        stuck.setUpdatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        operationMapper.insertIfAbsent(stuck);

        // 清理前他方完成结算 → 条件删除应影响 0 行
        operationMapper.setSettleBeforeDelete(true);
        ObjectNode resp = saveService.save(DOC, request);
        assertTrue("并发结算后不得删除", operationMapper.selectByOperationId("op-race") != null);
        assertTrue("必须回放已存回执而不是重跑", resp.path("replayed").asBoolean());
        assertEquals("不得重跑写入正式值", 0, valueMapper.count());
    }

    /**
     * 结构守卫（复核 BLOCKED 第六轮）：结算/删除 SQL **必须按 claim_token 判定**，
     * 不得按 request_sha256 —— 摘要相同也区分不了两次登记，旧请求会误结算/误删新登记。
     */
    public void testOperationSqlKeysOnClaimTokenNotRequestSha() throws Exception
    {
        String xml = readSource("src/main/resources/mapper/cmp/CmpFillOperationMapper.xml");
        String finish = sectionOf(xml, "<update id=\"finish\">", "</update>");
        assertTrue("finish 必须按 claim_token 条件更新", finish.contains("claim_token = #{claimToken}"));
        assertFalse("finish 不得按请求摘要判定（区分不了同内容两次登记）",
                finish.contains("request_sha256 = #{requestSha256}"));
        String deleteClaimed = sectionOf(xml, "<delete id=\"deleteIfClaimed\">", "</delete>");
        assertTrue("异常清理必须按 claim_token 条件删除",
                deleteClaimed.contains("claim_token = #{claimToken}"));
        String stale = sectionOf(xml, "<delete id=\"deleteIfStaleRunning\">", "</delete>");
        assertTrue("超时删除必须按 claim_token 条件执行",
                stale.contains("claim_token = #{claimToken}"));
        assertTrue("超时删除还必须比对 updated_at", stale.contains("updated_at = #{observedUpdatedAt}"));

        String saveSrc = readSource("src/main/java/com/ruoyi/cmp/service/CmpFillSaveService.java");
        assertFalse("异常清理不得按 operationId 无条件删除", saveSrc.contains("deleteByOperationId("));
    }

    private static String sectionOf(String text, String startMark, String endMark)
    {
        int start = text.indexOf(startMark);
        if (start < 0) return "";
        int end = text.indexOf(endMark, start);
        return end < 0 ? text.substring(start) : text.substring(start, end);
    }

    /**
     * 复核 BLOCKED 第六轮（同日容重登）：登记被替换成同一 operationId 的**新登记**后，
     * 旧请求的结算必须影响 0 行并回滚——不得把新登记改成 DONE。
     */
    public void testSameBodyReRegistrationCannotBeSettledByOldRequest() throws Exception
    {
        ObjectNode request = saveRequest("op-re-reg-same", setTarget(GROUP, null, false, "S1"));
        String sameSha = CanonicalJson.canonicalJsonSha256(request);
        operationMapper.setReRegisterBeforeFinish(sameSha);

        List<CmpPropertyValue> before = valueMapper.snapshot();
        try
        {
            saveService.save(DOC, request);
            fail("旧请求不得结算新登记");
        }
        catch (RuntimeException expected)
        {
            assertTrue(String.valueOf(expected.getMessage()).contains("影响行数"));
        }
        finally
        {
            valueMapper.restore(before);
        }
        com.ruoyi.cmp.domain.CmpFillOperation after = operationMapper.selectByOperationId("op-re-reg-same");
        assertNotNull("新登记不得被删除", after);
        assertEquals("新登记必须仍是 RUNNING（不得被旧请求结算）",
                com.ruoyi.cmp.domain.CmpFillOperation.STATE_RUNNING, after.getState());
        assertEquals("新登记应保持自己的标识", operationMapper.getLastReRegisteredClaim(), after.getClaimToken());
        assertEquals("不得留下正式值", 0, valueMapper.count());
    }

    /**
     * 复核 BLOCKED 第六轮（异内容重登）：旧请求结算失败后的异常清理**不得删除**新登记。
     */
    public void testDifferentBodyReRegistrationNotDeletedByOldCleanup() throws Exception
    {
        ObjectNode request = saveRequest("op-re-reg-diff", setTarget(GROUP, null, false, "S1"));
        operationMapper.setReRegisterBeforeFinish("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff");
        try
        {
            saveService.save(DOC, request);
            fail("旧请求不得结算新登记");
        }
        catch (RuntimeException expected)
        {
            assertTrue(expected.getMessage() != null);
        }
        com.ruoyi.cmp.domain.CmpFillOperation after = operationMapper.selectByOperationId("op-re-reg-diff");
        assertNotNull("异常清理后新登记必须仍在", after);
        assertEquals(com.ruoyi.cmp.domain.CmpFillOperation.STATE_RUNNING, after.getState());
        assertEquals("新登记标识不得被改动", operationMapper.getLastReRegisteredClaim(), after.getClaimToken());
    }

    /**
     * 复核 BLOCKED 第六轮（重读路径）：超时删除未命中后重读到 DONE，摘要不同必须拒绝，
     * 不得把他人操作的回执当成自己的结果回放。
     */
    public void testReplayAfterRereadRejectsDifferentBody() throws Exception
    {
        ObjectNode request = saveRequest("op-reread", setTarget(GROUP, null, false, "S1"));
        com.ruoyi.cmp.domain.CmpFillOperation stuck = new com.ruoyi.cmp.domain.CmpFillOperation();
        stuck.setOperationId("op-reread");
        stuck.setDocumentId(DOC);
        stuck.setRequestSha256("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        stuck.setClaimToken("claim-reread");
        stuck.setState(com.ruoyi.cmp.domain.CmpFillOperation.STATE_RUNNING);
        stuck.setCreatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        stuck.setUpdatedAt(new java.util.Date(System.currentTimeMillis() - 3600_000L));
        operationMapper.insertIfAbsent(stuck);
        // 清理前他方以不同内容结算
        operationMapper.setReplaceDoneBeforeDelete("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        try
        {
            saveService.save(DOC, request);
            fail("重读到不同内容的 DONE 必须拒绝，不得回放");
        }
        catch (CmpException e)
        {
            assertEquals("OPERATION_ID_REUSED", e.getErrorCode());
        }
        assertEquals("不得写入任何正式值", 0, valueMapper.count());
    }

    /**
     * 复核 BLOCKED 第七轮：`insertIfAbsent` 返回 0 且重读为 null（登记被撤销）时，
     * 必须**重新争取登记**而不是把 null 交给 replay（旧实现 NPE）。
     */
    public void testRegistrationRaceRetriesWhenRecordDisappears() throws Exception
    {
        operationMapper.setRejectInsert(1);      // 第一次抢占失败且登记不存在
        ObjectNode resp = saveService.save(DOC, saveRequest("op-race-reg",
                setTarget(GROUP, null, false, "S1")));
        assertEquals("重试后应正常保存", "SAVED", itemOf(resp, GROUP).path("status").asText());
        assertNotNull(operationMapper.selectByOperationId("op-race-reg"));
        assertEquals(com.ruoyi.cmp.domain.CmpFillOperation.STATE_DONE,
                operationMapper.selectByOperationId("op-race-reg").getState());
    }

    /** 反向：抢占始终失败（名额反复被撤销）→ 必须给明确可重试的错误，不得 NPE、不得写值。 */
    public void testRegistrationRaceGivesRetryableError() throws Exception
    {
        operationMapper.setRejectInsert(99);
        try
        {
            saveService.save(DOC, saveRequest("op-race-fail", setTarget(GROUP, null, false, "S1")));
            fail("抢占失败必须给出可重试错误");
        }
        catch (CmpException e)
        {
            assertEquals("OPERATION_REGISTRATION_RACE", e.getErrorCode());
            assertEquals(409, e.getHttpStatus());
        }
        assertEquals("不得写入正式值", 0, valueMapper.count());
        assertNull("不得留下登记", operationMapper.selectByOperationId("op-race-fail"));
    }

    private static String readSource(String rel)
    {
        try
        {
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(rel)),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
        catch (java.io.IOException e)
        {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ V1.1 小类写入拒绝

    /** 小类 ID 作为批量保存目标：逐项 FAILED（明确业务码），不写任何值。 */
    public void testLeafTargetIsRejectedWithExplicitCode() throws Exception
    {
        ObjectNode response = saveService.save(DOC, saveRequest("op-leaf-deny",
                setTarget(LEAF, null, false, "S1")));
        JsonNode item = itemOf(response, LEAF);
        assertEquals("FAILED", item.path("status").asText());
        assertEquals(CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, item.path("errorCode").asText());
        assertEquals("小类目标不得写入", 0, valueMapper.count());
        // 失败项是**正常逐项结果**：整笔仍登记并保存回执（FAILED），但没有任何正式值
        assertEquals("DONE", operationMapper.selectByOperationId("op-leaf-deny").getState());
    }

    /** 旧小类保存行不占块：同块仍可由大类正常保存。 */
    public void testLegacyLeafRowDoesNotOccupyBlocks() throws Exception
    {
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        value.put("propertyId", LEAF);
        com.fasterxml.jackson.databind.node.ArrayNode items = value.putArray("items");
        items.addObject().put("blockId", "B1");
        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC);
        row.setPropertyId(LEAF);
        row.setDocumentId(DOC);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(manifestSha);
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(true);
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(1);
        valueMapper.insert(row);

        ObjectNode response = saveService.save(DOC, saveRequest("op-after-leaf", setTarget(GROUP, null, false, "S1")));
        assertEquals("旧小类值不形成占用，大类可正常保存",
                "SAVED", itemOf(response, GROUP).path("status").asText());
        assertEquals(4, coverage().path("linkedBlocks").asInt());
    }

    // ------------------------------------------------------------------ 旧数据兼容

    public void testLegacyV2RowIsReadableButNotCounted() throws Exception
    {
        // 直接种入一条 v2 历史行（旧 B2 写出形态：无 targetKind/cleared 键）
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        value.put("propertyId", LEAF);
        com.fasterxml.jackson.databind.node.ArrayNode items = value.putArray("items");
        ObjectNode item = items.addObject();
        item.put("blockId", "B1");
        item.put("type", "text");
        item.put("order", 0);
        item.put("sectionId", "S1");
        item.put("page", 1);
        item.set("bbox", CanonicalJson.mapper().createArrayNode().add(1).add(2).add(3).add(4));
        item.put("text", "标题文本 verbatim");
        ObjectNode selection = value.putObject("selection");
        selection.putArray("sectionIds").add("S1");
        selection.putArray("resolvedSectionIds").add("S1");
        selection.put("includeDescendants", false);

        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC);
        row.setPropertyId(LEAF);
        row.setDocumentId(DOC);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(manifestSha);
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(false);
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(1);
        valueMapper.insert(row);

        ObjectNode workspace = workspaceService.workspace(DOC);
        JsonNode node = leafNodeOf(workspace, LEAF);
        assertEquals(1, node.path("versionNo").asInt());
        assertEquals("v2 行按 ITEM 读取", "ITEM", node.path("targetKind").asText());
        assertEquals("v2 行不是 stale（身份一致）", false, node.path("stale").asBoolean());
        assertEquals(1, node.path("selection").path("sectionIds").size());
        // V1.1 §3.2：小类历史值**不计入**大类当前覆盖与占用
        assertEquals("小类历史值不得计入当前覆盖", 0,
                ((ObjectNode) workspace.path("coverage")).path("linkedBlocks").asInt());
    }

    public void testOldIdentityValueIsStaleAndNotCounted() throws Exception
    {
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        com.fasterxml.jackson.databind.node.ArrayNode items = value.putArray("items");
        items.addObject().put("blockId", "B1");
        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC);
        row.setPropertyId(LEAF);
        row.setDocumentId(DOC);
        row.setResultRefJobId("pj-oldidentity0000000000000000000");
        row.setResultRefAttemptNo(1);
        row.setManifestSha256("0".concat(manifestSha.substring(1)));
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(false);
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(1);
        valueMapper.insert(row);

        ObjectNode workspace = workspaceService.workspace(DOC);
        JsonNode node = leafNodeOf(workspace, LEAF);
        assertEquals("旧身份必须标记待核对", true, node.path("stale").asBoolean());
        assertEquals("待核对不计入当前覆盖", 0,
                ((ObjectNode) workspace.path("coverage")).path("linkedBlocks").asInt());
    }

    // ------------------------------------------------------------------ 内容汇总

    public void testGroupContentMergesDirectAndLeafBlocksOnce() throws Exception
    {
        // 大类关联 S1（4 块）；叶子共享其中 B1（同一块跨目标）
        saveService.save(DOC, saveRequest("op-t1", setTarget(GROUP, null, false, "S1")));
        ObjectNode leafTarget = setTarget(GROUP2, null, true, "S1");
        ((com.fasterxml.jackson.databind.node.ArrayNode) leafTarget.path("sectionIds")).removeAll();
        ((com.fasterxml.jackson.databind.node.ArrayNode) leafTarget.path("sectionIds")).add("S1");
        saveService.save(DOC, saveRequest("op-t2", leafTarget));

        ObjectNode content = workspaceService.targetContent(DOC, GROUP);
        assertEquals("大类 + 叶子内容按块去重", 4, content.path("mergedCount").asInt());
        assertEquals(4, content.path("items").size());
        assertTrue("合并数不得超过 direct+descendant",
                content.path("mergedCount").asInt()
                        <= content.path("directCount").asInt() + content.path("descendantCount").asInt());
        int previousOrder = -1;
        for (JsonNode item : content.path("items"))
        {
            assertTrue("必须按文档顺序", item.path("order").asInt() >= previousOrder);
            previousOrder = item.path("order").asInt();
            assertTrue("每块至少一个 owner", item.path("owners").size() >= 1);
        }
        // B1 同时被大类与叶子引用
        JsonNode b1 = null;
        for (JsonNode item : content.path("items"))
        {
            if ("B1".equals(item.path("blockId").asText()))
            {
                b1 = item;
            }
        }
        assertNotNull(b1);
        assertEquals(2, b1.path("owners").size());
    }
}
