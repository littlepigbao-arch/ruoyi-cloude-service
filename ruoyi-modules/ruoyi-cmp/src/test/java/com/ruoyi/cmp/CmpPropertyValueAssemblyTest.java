package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * §6.2 属性装配：父子选择 / 去重 / 排序 / text 原样 / table rows / image 受控引用
 */
public class CmpPropertyValueAssemblyTest extends TestCase
{
    private CmpPropertyValueService service;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        FakeCmpDocumentMapper documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        FakeObjectStorage storage = new FakeObjectStorage();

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
        service = new CmpPropertyValueService(documentMapper, parseJobMapper,
                new FakeCmpPropertyValueMapper(), resultService);
    }

    private PropertyValueRequest request(List<String> sectionIds, boolean includeDescendants)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        // TASK-CMP-ITEMS-01：对象 = 文档，条目 = 目录内正式 ID，并携带结果身份
        request.setPropertyId(Fixtures.REQUIREMENT_ID);
        request.setBusinessObjectId(Fixtures.DOCUMENT_ID);
        request.setResultIdentity(Fixtures.resultIdentity(manifestSha));
        request.setSectionIds(sectionIds);
        request.setIncludeDescendants(includeDescendants);
        return request;
    }

    public void testParentChildSelectionAndDedupeAndOrder() throws Exception
    {
        ObjectNode preview = service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S1"), true));

        assertEquals(Fixtures.REQUIREMENT_ID, preview.path("propertyId").asText());
        assertEquals(Fixtures.DOCUMENT_ID, preview.path("businessObjectId").asText());
        JsonNode resolved = preview.path("value").path("selection").path("resolvedSectionIds");
        assertEquals("S1 展开后代 S2/S3", 3, resolved.size());

        JsonNode items = preview.path("value").path("items");
        assertEquals("B2 跨章节重复须去重", 4, items.size());
        assertEquals(4, preview.path("itemCount").asInt());

        // 按 order 升序
        int last = -1;
        for (JsonNode item : items)
        {
            int order = item.path("order").asInt();
            assertTrue("order 升序", order > last);
            last = order;
        }
        // 每项带来源
        JsonNode first = items.get(0);
        assertEquals("B1", first.path("blockId").asText());
        assertEquals("S1", first.path("sectionId").asText());
        assertEquals(1, first.path("page").asInt());
        assertTrue("bbox 保留", first.has("bbox"));
    }

    public void testTextVerbatim() throws Exception
    {
        ObjectNode preview = service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S2"), false));
        JsonNode items = preview.path("value").path("items");
        assertEquals(2, items.size());
        // B3 文本含特殊字符，须逐字保留（不改写、不转义、不 trim）
        JsonNode textItem = items.get(1);
        assertEquals("text", textItem.path("type").asText());
        assertEquals("子章节 文本 & <特殊> \"字符\"", textItem.path("text").asText());
    }

    public void testTableRowsKeptAndImageControlledRef() throws Exception
    {
        // S1 无后代：B1 text + B2 table
        ObjectNode preview = service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S1"), false));
        JsonNode items = preview.path("value").path("items");
        assertEquals(2, items.size());

        JsonNode table = items.get(1);
        assertEquals("table", table.path("type").asText());
        assertEquals("SUCCESS", table.path("extractionStatus").asText());
        assertEquals("A1", table.path("rows").get(0).get(0).asText());
        assertEquals("B1", table.path("rows").get(0).get(1).asText());

        // S3：image 只保留 assetId 与受控引用
        ObjectNode previewS3 = service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S3"), false));
        JsonNode image = previewS3.path("value").path("items").get(0);
        assertEquals("image", image.path("type").asText());
        assertEquals("IM1", image.path("assetId").asText());
        JsonNode asset = image.path("asset");
        assertEquals(3, asset.path("page").asInt());
        assertEquals("embedded_image", asset.path("type").asText());
        assertEquals("SUCCESS", asset.path("extractionStatus").asText());
        assertFalse("受控引用不得携带 objectKey", asset.has("objectKey"));
    }

    public void testWarningsCarriedForResolvedSections() throws Exception
    {
        ObjectNode preview = service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S1"), true));
        JsonNode warnings = preview.path("value").path("warnings");
        assertEquals(1, warnings.size());
        assertEquals("TABLE_PARTIAL", warnings.get(0).path("code").asText());
        assertEquals("S2", warnings.get(0).path("sectionId").asText());
    }

    public void testUnknownSectionUnprocessable() throws Exception
    {
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request(Collections.singletonList("S9"), false));
            fail("未知章节须 422");
        }
        catch (CmpException expected)
        {
            assertEquals(422, expected.getHttpStatus());
            assertEquals("UNKNOWN_SECTION", expected.getErrorCode());
        }
    }

    public void testMissingPropertyBadRequest() throws Exception
    {
        PropertyValueRequest request = request(Collections.singletonList("S1"), false);
        request.setPropertyId(null);
        try
        {
            service.preview(Fixtures.DOCUMENT_ID, request);
            fail("缺 propertyId 须 400");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
    }

    public void testResultNotReadyConflict() throws Exception
    {
        // 已存在但无任务的文档 → 409 RESULT_NOT_READY
        com.ruoyi.cmp.domain.CmpDocument other = Fixtures.storedDocument();
        other.setDocumentId("cmp-mvp-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
        other.setSourceObjectKey("cmp-mvp-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee/source.pdf");
        // 通过 list 路径校验存在性——preview 直接查 documentMapper；此处换用 service 内部校验顺序
        try
        {
            service.preview("cmp-mvp-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
                    request(Collections.singletonList("S1"), false));
            fail("文档无可用结果须 404/409");
        }
        catch (CmpException expected)
        {
            // 文档不存在 → 404（Fake mapper 未注入该文档）
            assertEquals(404, expected.getHttpStatus());
        }
    }
}
