package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

/**
 * V1.1 §4.4：旧逐条装配入口（{@code preview}）已停止服务，只保留受控拒绝。
 *
 * <p>原先"父子选择 / 去重 / 排序 / text 原样 / table rows / image 受控引用"等装配用例
 * 依赖旧逐条入口写入语义，V1.1 起该语义不再对外可用，故逐条转为**拒绝矩阵**用例：
 * 每个用例验证一种拒绝维度（错误码差异、校验先后顺序、未触碰存储/未落行），
 * 避免留下断言完全相同的重复用例。</p>
 *
 * @author ruoyi
 */
public class CmpPropertyValueAssemblyTest extends TestCase
{
    /** 目录内合法大类：可写目标，但旧逐条入口仍只读。 */
    private static final String GROUP_ID = "CMP-G01";
    /** 未在 FakeCmpDocumentMapper 注册的文档。 */
    private static final String UNREGISTERED_DOCUMENT_ID = "cmp-mvp-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";

    private CountingObjectStorage storage;
    private FakeCmpPropertyValueMapper valueMapper;
    private CmpPropertyValueService service;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        FakeCmpDocumentMapper documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        // 计数版存储：拒绝用例断言"旧逐条入口一次都没碰 manifest/structure/资产"
        storage = new CountingObjectStorage();
        valueMapper = new FakeCmpPropertyValueMapper();

        // 配套 manifest / structure 入库 + SUCCEEDED 任务
        byte[] structureBytes = Fixtures.structureBytes();
        String structureSha = CmpIds.sha256Hex(structureBytes);
        ObjectNode manifest = Fixtures.manifest(structureBytes, structureSha);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, structureBytes);
        // R2-2：结果可用性现在核验资产实物，正例夹具必须包含真实资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        manifestSha = CmpIds.sha256Hex(manifestBytes);
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);
        documentMapper.insert(Fixtures.storedDocument());

        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpPropertyValueService(documentMapper, parseJobMapper, valueMapper, resultService);
    }

    private PropertyValueRequest request(String propertyId, String... sectionIds)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        request.setPropertyId(propertyId);
        request.setBusinessObjectId(Fixtures.DOCUMENT_ID);
        request.setResultIdentity(Fixtures.resultIdentity(manifestSha));
        request.setSectionIds(java.util.Arrays.asList(sectionIds));
        request.setIncludeDescendants(true);
        return request;
    }

    private CmpException previewRejected(String label, PropertyValueRequest request)
    {
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request);
            fail(label + " 必须被拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(label + " 不得读取任何对象存储", 0, storage.getCalls());
            assertEquals(label + " 不得写入任何行", 0, valueMapper.count());
            return expected;
        }
        throw new AssertionError("不可达");
    }

    /** 小类目标：422 FILL_TARGET_NOT_GROUP，消息点名具体小类。 */
    public void testLeafTargetRejectedAsNotGroup()
    {
        CmpException rejected = previewRejected("小类目标",
                request(Fixtures.REQUIREMENT_ID, "S1"));
        assertEquals(422, rejected.getHttpStatus());
        assertEquals("FILL_TARGET_NOT_GROUP", rejected.getErrorCode());
        assertTrue("消息须点名被拒小类", rejected.getMessage().contains(Fixtures.REQUIREMENT_ID));
    }

    /** 大类目标：422 LEGACY_ENTRY_READ_ONLY，消息须指路到新的填充工作台。 */
    public void testGroupTargetRejectedAsLegacyReadOnly()
    {
        CmpException rejected = previewRejected("大类目标", request(GROUP_ID, "S1"));
        assertEquals(422, rejected.getHttpStatus());
        assertEquals("LEGACY_ENTRY_READ_ONLY", rejected.getErrorCode());
        assertTrue("消息须指路到填充工作台", rejected.getMessage().contains("工作台"));
    }

    /** 形似大类但不存在的 ID：REQUIREMENT_UNKNOWN，不得误报为小类拒绝。 */
    public void testUnknownGroupShapedTargetRejectedAsUnknown()
    {
        CmpException rejected = previewRejected("未知大类", request("CMP-G99", "S1"));
        assertEquals(422, rejected.getHttpStatus());
        assertEquals("REQUIREMENT_UNKNOWN", rejected.getErrorCode());
        assertTrue("消息须点名未知目标", rejected.getMessage().contains("CMP-G99"));
    }

    /** propertyId 缺失先于章节解析：即使章节非法也返回 400 MISSING_PROPERTY_ID。 */
    public void testMissingPropertyIdRejectedBeforeSectionResolution()
    {
        CmpException rejected = previewRejected("缺 propertyId",
                request(null, "S9"));
        assertEquals(400, rejected.getHttpStatus());
        assertEquals("MISSING_PROPERTY_ID", rejected.getErrorCode());
    }

    /** 请求体整体缺失：400 INVALID_REQUEST（与缺字段区分）。 */
    public void testInvalidRequestBodyRejected()
    {
        CmpException rejected = previewRejected("缺请求体", null);
        assertEquals(400, rejected.getHttpStatus());
        assertEquals("INVALID_REQUEST", rejected.getErrorCode());
    }

    /** 只读拒绝先于文档存在性校验：未知文档同样返回 422，而不是 404 DOCUMENT_NOT_FOUND。 */
    public void testRejectionPrecedesDocumentLookup()
    {
        try
        {
            service.preview(UNREGISTERED_DOCUMENT_ID, request(Fixtures.REQUIREMENT_ID, "S1"));
            fail("旧入口必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(422, expected.getHttpStatus());
            assertEquals("FILL_TARGET_NOT_GROUP", expected.getErrorCode());
            assertEquals("不得读取任何对象存储", 0, storage.getCalls());
        }
    }

    /**
     * 只读拒绝先于章节解析：章节合法与否都不影响拒绝结果，也不会出现 UNKNOWN_SECTION。
     */
    public void testRejectionPrecedesSectionResolution()
    {
        CmpException groupRejected = previewRejected("大类目标 + 未知章节", request(GROUP_ID, "S9"));
        assertEquals(422, groupRejected.getHttpStatus());
        assertEquals("LEGACY_ENTRY_READ_ONLY", groupRejected.getErrorCode());

        CmpException leafRejected = previewRejected("小类目标 + 未知章节",
                request(Fixtures.REQUIREMENT_ID, "S9"));
        assertEquals(422, leafRejected.getHttpStatus());
        assertEquals("FILL_TARGET_NOT_GROUP", leafRejected.getErrorCode());
    }
}
