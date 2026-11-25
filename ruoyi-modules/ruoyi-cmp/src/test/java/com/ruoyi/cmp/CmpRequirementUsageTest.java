package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
import com.ruoyi.cmp.service.CmpRequirementUsageService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Arrays;

/**
 * 内容占用与原子保存（TASK-CMP-UX-IMPORT-02 §5.2 / §5.3）。
 *
 * <p>覆盖：同条目/跨条目重复使用一律 409；同名不同块、不同结果版本、不同文档
 * 不误冲突；占用不可核验不当空闲；冲突不消耗版本；content-usage 只读接口形状。</p>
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
                new com.ruoyi.cmp.service.CmpRequirementCatalog(), resultService);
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

    // ---------------------------------------------------------- 核心：一次性占用

    /** 同一结果版本、同一条目重复保存同一块 → 409，且不新增行。 */
    public void testSameItemSameContentRejected() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        int before = valueMapper.allRows().size();
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
            fail("同条目同内容不得再次保存");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED, expected.getErrorCode());
            assertEquals(409, expected.getHttpStatus());
        }
        assertEquals("冲突不得新增版本", before, valueMapper.allRows().size());
    }

    /** 跨条目使用已占用块 → 409。 */
    public void testCrossItemSameContentRejected() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID_2, "S1"));
            fail("跨条目重复使用同一块必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED, expected.getErrorCode());
        }
    }

    /** 父子章节引用同一块（S1 与 S2 共有 B2）同样冲突。 */
    public void testParentChildSharedBlockConflicts() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));      // B1, B2
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID_2, "S2")); // B2, B3
            fail("父子共享块必须冲突");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED, expected.getErrorCode());
            assertTrue("冲突信息应指出 B2", expected.getMessage().contains("B2"));
        }
    }

    /** 完全不重叠的内容仍可保存，版本正常递增。 */
    public void testDisjointContentStillSaves() throws Exception
    {
        PropertyValueView v1 = service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S3"));  // B4
        PropertyValueView v2 = service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));  // B1,B2
        assertEquals(1, v1.getVersionNo().intValue());
        assertEquals(2, v2.getVersionNo().intValue());
    }

    /** 冲突时不消耗版本：后续合法保存仍从 1 开始。 */
    public void testConflictDoesNotConsumeVersion() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID_2, "S1"));
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
            fail("应冲突");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED, expected.getErrorCode());
        }
        PropertyValueView ok = service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S3"));
        assertEquals("冲突不消耗版本", 1, ok.getVersionNo().intValue());
    }

    // ---------------------------------------------------------- 不误冲突

    /** 不同结果版本不互相污染（旧版本的占用不影响新版本）。 */
    public void testDifferentResultVersionNotPolluted() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        // 构造新结果版本：换一份 manifest（内容相同但身份不同）
        ObjectNode newIdentity = com.ruoyi.cmp.util.CanonicalJson.obj();
        newIdentity.put("jobId", "pj-second-result");
        newIdentity.put("attemptNo", 2);
        // 用于断言：不同 identity 的占用互不影响（直接对 usage 求值）
        ResultIdentity other = new ResultIdentity();
        other.setJobId("pj-second-result");
        other.setAttemptNo(2);
        other.setManifestSha256(String.join("", java.util.Collections.nCopies(64, "c")));
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, other);
        assertTrue("新版本可核验", u.isVerifiable());
        assertEquals("不同结果版本无占用", 0, u.blockCount());
    }

    /** 不同文档不互相污染。 */
    public void testDifferentDocumentNotPolluted() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        ResultIdentity id = Fixtures.resultIdentity(manifestSha);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_B, id);
        assertEquals("其他文档无占用", 0, u.blockCount());
    }

    /** 相同 assetId 不是占用键（图片块按 blockId 判定）。 */
    public void testSameAssetIdIsNotOccupancyKey() throws Exception
    {
        // S3 只含 B4（image, assetId=IM1）；占用应记录 B4 而非 IM1
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S3"));
        ResultIdentity id = Fixtures.resultIdentity(manifestSha);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, id);
        assertTrue(u.isBlockUsed("B4"));
        assertFalse("assetId 不是占用键", u.isBlockUsed("IM1"));
    }

    // ---------------------------------------------------------- 不可核验

    /** v2 行 JSON 损坏 → 占用不可核验，保存被拒而不是当作空闲。 */
    public void testCorruptedRowMakesUsageUnverifiable() throws Exception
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

        ResultIdentity id = Fixtures.resultIdentity(manifestSha);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, id);
        assertFalse("缺 blockId 的行必须判为不可核验", u.isVerifiable());
        assertNotNull("应给出可定位的问题说明", u.getProblemDetail());
        assertTrue(u.getProblemDetail().contains(String.valueOf(broken.getId())));

        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S3"));
            fail("占用不可核验时不得继续保存");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.USAGE_NOT_VERIFIABLE, expected.getErrorCode());
        }
    }

    // ---------------------------------------------------------- 截断边界（.cux2 P1-1）

    /** 构造一条含指定 blockId 集合的 v2 行并直接落库（绕过保存校验）。 */
    private CmpPropertyValue rawV2Row(String propertyId, int versionNo, java.util.List<String> blockIds)
    {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < blockIds.size(); i++)
        {
            if (i > 0) items.append(',');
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
        return row;
    }

    /** 恰好等于上限：仍可用于写入。 */
    public void testUsageExactlyAtLimitIsUsable()
    {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < CmpRequirementUsageService.MAX_USAGE_BLOCKS; i++)
        {
            ids.add("L" + i);
        }
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, ids);
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, Fixtures.resultIdentity(manifestSha));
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
        CmpRequirementUsageService.Usage u = usage.computeUsage(DOC_A, Fixtures.resultIdentity(manifestSha));
        assertTrue("结果仍可展示", u.isVerifiable());
        assertTrue("必须标记截断", u.isTruncated());
        assertFalse("截断结果不得用于写入", u.isUsableForWrite());
    }

    /** 截断后保存必须 409 且零新增（真实服务路径）。 */
    public void testSaveRejectedWhenUsageTruncated() throws Exception
    {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i <= CmpRequirementUsageService.MAX_USAGE_BLOCKS; i++)
        {
            ids.add("L" + i);
        }
        rawV2Row(Fixtures.REQUIREMENT_ID, 1, ids);
        int before = valueMapper.allRows().size();
        try
        {
            service.save(DOC_A, req(Fixtures.REQUIREMENT_ID_2, "S1"));
            fail("占用截断时不得保存");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpRequirementUsageService.USAGE_NOT_VERIFIABLE, expected.getErrorCode());
            assertEquals(409, expected.getHttpStatus());
        }
        assertEquals("截断拒绝必须零插入", before, valueMapper.allRows().size());
    }

    // ---------------------------------------------------------- content-usage 只读接口

    /** 接口形状：documentId / resultIdentity / verifiable / blocks 明细。 */
    public void testContentUsageResponseShape() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        ObjectNode resp = overview.contentUsage(DOC_A);
        assertEquals(DOC_A, resp.path("documentId").asText());
        assertTrue(resp.path("verifiable").asBoolean());
        assertEquals(Fixtures.JOB_ID, resp.path("resultIdentity").path("jobId").asText());
        int blocks = resp.path("blocks").size();
        assertEquals("S1 含 B1、B2 两块", 2, blocks);
        boolean foundB1 = false;
        for (com.fasterxml.jackson.databind.JsonNode b : resp.path("blocks"))
        {
            if ("B1".equals(b.path("blockId").asText()))
            {
                foundB1 = true;
                assertEquals(Fixtures.REQUIREMENT_ID, b.path("propertyIds").get(0).asText());
                assertTrue(b.path("valueIds").size() == 1);
            }
        }
        assertTrue("应列出 B1 及其所有者", foundB1);
    }

    /** 只读：查询占用不创建行、不改历史。 */
    public void testContentUsageIsReadOnly() throws Exception
    {
        service.save(DOC_A, req(Fixtures.REQUIREMENT_ID, "S1"));
        int rows = valueMapper.allRows().size();
        int jobs = parseJobMapper.all().size();
        overview.contentUsage(DOC_A);
        overview.contentUsage(DOC_A);
        assertEquals("查询不得新增属性值", rows, valueMapper.allRows().size());
        assertEquals("查询不得创建解析任务", jobs, parseJobMapper.all().size());
    }
}
