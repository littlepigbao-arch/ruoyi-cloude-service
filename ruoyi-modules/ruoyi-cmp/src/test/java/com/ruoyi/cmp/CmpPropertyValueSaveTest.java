package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Collections;
import java.util.List;

/**
 * B2 保存：追加新版本（version_no+1），旧行保留不更新
 */
public class CmpPropertyValueSaveTest extends TestCase
{
    private FakeCmpPropertyValueMapper valueMapper;
    private CmpPropertyValueService service;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        FakeCmpDocumentMapper documentMapper = new FakeCmpDocumentMapper();
        FakeCmpParseJobMapper parseJobMapper = new FakeCmpParseJobMapper();
        FakeObjectStorage storage = new FakeObjectStorage();
        valueMapper = new FakeCmpPropertyValueMapper();

        byte[] structureBytes = Fixtures.structureBytes();
        ObjectNode manifest = Fixtures.manifest(structureBytes, CmpIds.sha256Hex(structureBytes));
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

    /**
     * TASK-CMP-ITEMS-01：对象固定为文档（businessObjectId=documentId），
     * 条目使用目录内正式 ID；携带与服务端一致的结果身份。
     */
    private PropertyValueRequest request(String businessObjectId, String propertyId)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        request.setPropertyId(propertyId);
        request.setBusinessObjectId(businessObjectId);
        request.setResultIdentity(Fixtures.resultIdentity(manifestSha));
        request.setSectionIds(Collections.singletonList("S1"));
        request.setIncludeDescendants(true);
        return request;
    }

    public void testSaveAppendsVersionAndKeepsOldRows() throws Exception
    {
        PropertyValueView v1 = service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        assertEquals("首个版本为 1", 1, v1.getVersionNo().intValue());
        assertEquals(4, v1.getItemCount().intValue());
        assertNotNull(v1.getValueSha256());
        assertEquals(Fixtures.JOB_ID, v1.getResult().getJobId());

        PropertyValueView v2 = service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        assertEquals("第二次保存版本递增", 2, v2.getVersionNo().intValue());

        List<CmpPropertyValue> rows = valueMapper.allRows();
        assertEquals("追加式共两行", 2, rows.size());

        // 旧行完全 untouched
        CmpPropertyValue oldRow = rows.get(0);
        assertEquals("旧行版本保持 1", 1, oldRow.getVersionNo().intValue());
        assertEquals(v1.getValueSha256(), oldRow.getValueSha256());
        assertEquals(Fixtures.JOB_ID, oldRow.getResultRefJobId());

        // value_sha256 为 value_json 规范 SHA（可重算核验）
        String expectedSha = CanonicalJson.canonicalJsonSha256(
                CanonicalJson.parseObject(oldRow.getValueJson()));
        assertEquals(expectedSha, oldRow.getValueSha256());
    }

    /**
     * 版本按 (对象, 条目) 独立分配。
     *
     * TASK-CMP-ITEMS-01 起对象恒等于文档，因此"对象不同"在正式写入中不再出现；
     * 这里改为验证**不同条目**版本互不影响（同一隔离语义），并保留原行数断言。
     */
    public void testVersionsAreScopedByBusinessObjectAndProperty() throws Exception
    {
        service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        PropertyValueView other = service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID_2));
        assertEquals("不同条目版本独立", 1, other.getVersionNo().intValue());
        assertEquals(3, valueMapper.allRows().size());
    }

    public void testListDescendingByVersionAndSpecificVersion() throws Exception
    {
        service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));
        service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID));

        List<PropertyValueView> all = service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, null);
        assertEquals(3, all.size());
        assertEquals("降序", 3, all.get(0).getVersionNo().intValue());
        assertEquals(2, all.get(1).getVersionNo().intValue());
        assertEquals(1, all.get(2).getVersionNo().intValue());

        List<PropertyValueView> specific = service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, 2);
        assertEquals(1, specific.size());
        assertEquals(2, specific.get(0).getVersionNo().intValue());

        try
        {
            service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, 99);
            fail("不存在版本须 404");
        }
        catch (com.ruoyi.cmp.service.CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
        }
    }

    public void testListMissingFilterBadRequest() throws Exception
    {
        try
        {
            service.list(Fixtures.DOCUMENT_ID, null, Fixtures.REQUIREMENT_ID, null);
            fail("缺 businessObjectId 须 400");
        }
        catch (com.ruoyi.cmp.service.CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
    }

    public void testListUnknownDocumentNotFound() throws Exception
    {
        try
        {
            service.list("cmp-mvp-ffffffffffffffffffffffffffffffff", Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, null);
            fail("未知文档须 404");
        }
        catch (com.ruoyi.cmp.service.CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("DOCUMENT_NOT_FOUND", expected.getErrorCode());
        }
    }
}
