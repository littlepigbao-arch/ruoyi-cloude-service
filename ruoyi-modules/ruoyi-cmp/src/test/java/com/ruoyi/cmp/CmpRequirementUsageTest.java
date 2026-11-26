package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
import com.ruoyi.cmp.service.CmpRequirementUsageService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Arrays;

/**
 * 内容占用与 content-usage 只读接口（V1.1）。
 *
 * <p>V1.1 后占用/版本的**写入侧**保护（同块重复占用 409、版本冲突、截断拒绝写入）
 * 归工作台保存路径，已由 {@code CmpFillWorkspaceTest} 覆盖；旧逐条入口不再写入。
 * 因此本类聚焦**读侧**语义，全部以直接种入的落库行为前提：</p>
 * <ul>
 *   <li>占用键 = documentId + 完整 resultIdentity + items[].blockId（assetId 不是键）；</li>
 *   <li>不同结果版本、不同文档互不污染；occupancy 不可核验 ≠ 空闲；</li>
 *   <li>上限截断必须显式标记（不可用于写入判定）；</li>
 *   <li>content-usage 接口形状与只读性。</li>
 * </ul>
 * 旧"逐条保存冲突"用例改为读侧不变量断言或 V1.1 入口拒绝断言（错误码不再是占用冲突）。
 */
public class CmpRequirementUsageTest extends TestCase
{
    private static final String DOC_A = Fixtures.DOCUMENT_ID;
    private static final String DOC_B = "cmp-mvp-ffffffffffffffffffffffffffffff";

    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeCmpPropertyValueMapper valueMapper;
    private FakeObjectStorage storage;
    private CmpResultService resultService;
    private CmpPropertyValueService service;
    private CmpRequirementOverviewService overview;
    private CmpRequirementUsageService usage;
    private String manifestSha;

    @Override
    protected void setUp() throws Exception
    {
        documentMapper = new FakeCmpDocumentMapper();
        parseJobMapper = new FakeCmpParseJobMapper();
        valueMapper = new FakeCmpPropertyValueMapper();
        storage = new FakeObjectStorage();

        CmpProperties props = new CmpProperties();
        props.getBuckets().setSource("cmp-source");
        props.getBuckets().setStructure("cmp-structured");
        props.getBuckets().setAssets("cmp-assets");

        byte[] structureBytes = Fixtures.structureBytes();
        ObjectNode manifest = Fixtures.manifest(structureBytes, CmpIds.sha256Hex(structureBytes));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        manifestSha = CmpIds.sha256Hex(manifestBytes);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);

        parseJobMapper.insert(Fixtures.succeededJob(manifestSha));
        documentMapper.insert(Fixtures.storedDocument());

        resultService = new CmpResultService(parseJobMapper, storage, props);
        usage = new CmpRequirementUsageService(valueMapper);
        service = new CmpPropertyValueService(documentMapper, parseJobMapper, valueMapper, resultService);
        service.setUsageService(usage);
        overview = new CmpRequirementOverviewService(documentMapper, parseJobMapper, valueMapper,
                new CmpRequirementCatalog(), resultService);
        overview.setUsageService(usage);
    }

    private PropertyValueRequest req(String propertyId, String... sectionIds)
    {
        PropertyValueRequest r = new PropertyValueRequest();
        r.setPropertyId(propertyId);
        r.setBusinessObjectId(DOC_A);
        r.setResultIdentity(Fixtures.resultIdentity(manifestSha));
        r.setSectionIds(Arrays.asList(sectionIds));
        r.setIncludeDescendants(false);
        return r;
    }

    private ResultIdentity currentIdentity()
    {
        return Fixtures.resultIdentity(manifestSha);
    }

    /**
     * 构造一条 v2 行并直接落库（绕过已关闭的旧写入路径）：items[].blockId 为唯一占用键，
     * resultRef 三元组与当前结果一致。
     */
    private CmpPropertyValue rawV2Row(String propertyId, int versionNo, java.util.List<String> blockIds)
    {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < blockIds.size(); i++)
        {
            if (i > 0)
            {
                items.append(',');
            }
            items.append("{\"blockId\":\"").append(blockIds.get(i)).append("\",\"type\":\"text\"}");
        }
        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC_A);
        row.setPropertyId(propertyId);
        row.setDocumentId(DOC_A);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(manifestSha);
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(false);
        row.setValueJson("{\"schemaVersion\":\"cmp-property-value-2\",\"items\":[" + items + "]}");
        row.setValueSha256(CmpIds.sha256Hex("x".getBytes()));
        row.setVersionNo(versionNo);
        row.setCreatedAt(new java.util.Date());
        valueMapper.insert(row);
        return valueMapper.selectById(row.getId());
    }

    // ---------------------------------------------------------- 占用读模型（跨条目共享块）

    /**
     * 同一块被两个条目引用（生产写入侧会拒绝这种重复占用，此处直接种入以验证读模型）：
     * content-usage 必须把两个所有者都列出，未占用块不得误报占用。
     */
    public void testSeededSharedBlockReportsAllOwners()
    {
        CmpPropertyValue first = rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        CmpPropertyValue second = rawV2Row(Fixtures.REQUIREMENT_ID_2, 1, Arrays.asList("B2", "B3"));

        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertTrue(u.isVerifiable());
        assertFalse(u.isTruncated());
        assertTrue("共享块 B2 必须计入占用", u.isBlockUsed("B2"));
        assertEquals("B2 必须列出两个所有者", 2, u.propertyIdsOf("B2").size());
        assertTrue(u.propertyIdsOf("B2").contains(Fixtures.REQUIREMENT_ID));
        assertTrue(u.propertyIdsOf("B2").contains(Fixtures.REQUIREMENT_ID_2));
        assertTrue(u.valueIdsOf("B2").contains(first.getId()));
        assertTrue(u.valueIdsOf("B2").contains(second.getId()));
        assertFalse("未占用块不得误报（B4 只在 S3）", u.isBlockUsed("B4"));
    }

    // ---------------------------------------------------------- 不误冲突（读模型隔离）

    /** 不同结果版本不互相污染（旧身份的行不参与当前身份占用）。 */
    public void testDifferentResultVersionNotPolluted()
    {
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        ResultIdentity other = new ResultIdentity();
        other.setJobId("pj-second-result");
        other.setAttemptNo(2);
        other.setManifestSha256(String.join("", java.util.Collections.nCopies(64, "c")));

        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, other);
        assertTrue("新版本可核验", u.isVerifiable());
        assertEquals("不同结果版本无占用", 0, u.blockCount());
    }

    /** 不同文档不互相污染。 */
    public void testDifferentDocumentNotPolluted()
    {
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_B, currentIdentity());
        assertEquals("其他文档无占用", 0, u.blockCount());
    }

    /** 相同 assetId 不是占用键（图片块按 blockId 判定）。 */
    public void testSameAssetIdIsNotOccupancyKey()
    {
        // B4 对应 image 块（assetId=IM1）；占用应记录 B4 而非 IM1
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, java.util.Collections.singletonList("B4"));
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertTrue(u.isBlockUsed("B4"));
        assertFalse("assetId 不是占用键", u.isBlockUsed("IM1"));
    }

    // ---------------------------------------------------------- 不可核验

    /** v2 行 JSON 损坏 → 占用不可核验，不得当作空闲（不可用于写入判定）。 */
    public void testCorruptedRowMakesUsageUnverifiable()
    {
        CmpPropertyValue broken = new CmpPropertyValue();
        broken.setBusinessObjectId(DOC_A);
        broken.setPropertyId(Fixtures.REQUIREMENT_ID);
        broken.setDocumentId(DOC_A);
        broken.setResultRefJobId(Fixtures.JOB_ID);
        broken.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        broken.setManifestSha256(manifestSha);
        broken.setSectionIdsJson("[\"S1\"]");
        broken.setIncludeDescendants(false);
        broken.setValueJson("{\"schemaVersion\":\"cmp-property-value-2\",\"items\":[{\"type\":\"text\"}]}"); // 缺 blockId
        broken.setValueSha256(CmpIds.sha256Hex("{}".getBytes()));
        broken.setVersionNo(1);
        broken.setCreatedAt(new java.util.Date());
        valueMapper.insert(broken);

        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertFalse("缺 blockId 的行必须判为不可核验", u.isVerifiable());
        assertFalse("不可核验不得用于写入判定", u.isUsableForWrite());
        assertNotNull("应给出可定位的问题说明", u.getProblemDetail());
        assertTrue(u.getProblemDetail().contains(String.valueOf(broken.getId())));
    }

    // ---------------------------------------------------------- 截断边界（.cux2 P1-1）

    /** 恰好等于上限：仍可用于写入。 */
    public void testUsageExactlyAtLimitIsUsable()
    {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < CmpRequirementUsageService.MAX_USAGE_BLOCKS; i++)
        {
            ids.add("L" + i);
        }
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, ids);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertTrue(u.isVerifiable());
        assertFalse(u.isTruncated());
        assertTrue("等于上限仍可用", u.isUsableForWrite());
    }

    /** 超过上限：不可用于写入（复核 P1-1），即便 isVerifiable 为真。 */
    public void testUsageOverLimitIsNotUsableForWrite()
    {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i <= CmpRequirementUsageService.MAX_USAGE_BLOCKS; i++)
        {
            ids.add("L" + i);
        }
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, ids);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertTrue("结果仍可展示", u.isVerifiable());
        assertTrue("必须标记截断", u.isTruncated());
        assertFalse("截断结果不得用于写入", u.isUsableForWrite());
    }

    /** content-usage 接口在截断时必须显式回报（前端据此禁用操作），不返回"剩余全部可用"结论。 */
    public void testContentUsageReportsTruncation() throws Exception
    {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i <= CmpRequirementUsageService.MAX_USAGE_BLOCKS; i++)
        {
            ids.add("L" + i);
        }
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, ids);

        ObjectNode resp = overview.contentUsage(DOC_A);
        assertTrue("可核验", resp.path("verifiable").asBoolean());
        assertTrue("必须标记截断", resp.path("truncated").asBoolean());
        assertEquals(CmpRequirementUsageService.MAX_USAGE_BLOCKS + 1,
                resp.path("usedBlockCount").asInt());
    }

    // ---------------------------------------------------------- content-usage 只读接口

    /** 接口形状：documentId / resultIdentity / verifiable / blocks 明细。 */
    public void testContentUsageResponseShape() throws Exception
    {
        CmpPropertyValue row = rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        ObjectNode resp = overview.contentUsage(DOC_A);
        assertEquals(DOC_A, resp.path("documentId").asText());
        assertTrue(resp.path("verifiable").asBoolean());
        assertFalse(resp.path("truncated").asBoolean());
        assertEquals(Fixtures.JOB_ID, resp.path("resultIdentity").path("jobId").asText());
        assertEquals(Fixtures.ATTEMPT_NO, resp.path("resultIdentity").path("attemptNo").asInt());
        assertEquals(manifestSha, resp.path("resultIdentity").path("manifestSha256").asText());
        assertEquals("种入行含 B1、B2 两块", 2, resp.path("blocks").size());
        boolean foundB1 = false;
        for (com.fasterxml.jackson.databind.JsonNode b : resp.path("blocks"))
        {
            if ("B1".equals(b.path("blockId").asText()))
            {
                foundB1 = true;
                assertEquals(Fixtures.REQUIREMENT_ID, b.path("propertyIds").get(0).asText());
                assertEquals(row.getId().longValue(), b.path("valueIds").get(0).asLong());
                assertEquals(1, b.path("valueIds").size());
            }
        }
        assertTrue("应列出 B1 及其所有者", foundB1);
    }

    /** 只读：查询占用不创建行、不改历史。 */
    public void testContentUsageIsReadOnly() throws Exception
    {
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        int rows = valueMapper.allRows().size();
        int jobs = parseJobMapper.all().size();
        overview.contentUsage(DOC_A);
        overview.contentUsage(DOC_A);
        assertEquals("查询不得新增属性值", rows, valueMapper.allRows().size());
        assertEquals("查询不得创建解析任务", jobs, parseJobMapper.all().size());
    }

    // ---------------------------------------------------------- V1.1 入口关闭（占用侧视角）

    /**
     * 旧逐条保存已不可写：即便当前结果下存在已占用块，返回的也是入口关闭错误
     * {@code FILL_TARGET_NOT_GROUP}（不再是占用冲突 {@code CONTENT_ALREADY_ASSIGNED}），
     * 且种入的占用行原样保留、空闲块仍为空闲。
     */
    public void testLegacySaveRejectedWithoutTouchingSeededOccupancy() throws Exception
    {
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));
        int before = valueMapper.count();
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID_2, "S1"));
            fail("旧逐条入口不得再写入");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, expected.getErrorCode());
            assertEquals(422, expected.getHttpStatus());
            assertFalse("不得回报为占用冲突",
                    CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED
                            .equals(expected.getErrorCode()));
        }
        assertEquals("拒绝必须零新增行", before, valueMapper.count());
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, currentIdentity());
        assertTrue("原有占用保持不变", u.isBlockUsed("B2"));
        assertFalse("S3 的 B4 仍为空闲", u.isBlockUsed("B4"));
    }
}
