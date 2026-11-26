package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ArrayNode;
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
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * 属性值 B2/B3：V1.1 起旧逐条入口**停止写入**（只读），历史版本回查路径保持不变。
 *
 * <p>本类覆盖两件事：
 * <ol>
 *   <li>旧逐条入口（{@code preview}/{@code save}）对四类输入的受控拒绝
 *       （400 MISSING_PROPERTY_ID / 422 FILL_TARGET_NOT_GROUP /
 *       422 LEGACY_ENTRY_READ_ONLY / 422 REQUIREMENT_UNKNOWN），且不落任何行；</li>
 *   <li>旧读取路径 {@code list} 的历史回查语义：版本降序、精确版本、跨文档拒绝、
 *       未知文档 404、缺过滤 400。行数据由替身直接播种，不再经过 service.save。</li>
 * </ol>
 *
 * @author ruoyi
 */
public class CmpPropertyValueSaveTest extends TestCase
{
    /** 第二个文档，用于跨文档读取拒绝。 */
    private static final String OTHER_DOCUMENT_ID = "cmp-mvp-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    /** 目录内合法大类（可写目标，但旧逐条入口仍然只读）。 */
    private static final String GROUP_ID = "CMP-G01";

    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpPropertyValueMapper valueMapper;
    private CmpPropertyValueService service;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        documentMapper = new FakeCmpDocumentMapper();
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
     * 旧逐条请求：对象固定为文档（businessObjectId=documentId），携带与服务端一致的结果身份。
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

    /** 旧逐条入口调用（允许抛 CmpException，供断言统一包裹）。 */
    private interface LegacyCall
    {
        void run() throws CmpException;
    }

    /**
     * 断言受控拒绝：精确 HTTP 状态 + 错误码，并且**没有写入任何行**。
     */
    private void assertRejected(String label, int expectedStatus, String expectedCode, LegacyCall call)
    {
        int before = valueMapper.count();
        try
        {
            call.run();
            fail(label + " 必须被拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(label + " HTTP 状态", expectedStatus, expected.getHttpStatus());
            assertEquals(label + " 错误码", expectedCode, expected.getErrorCode());
        }
        assertEquals(label + " 不得写入任何行", before, valueMapper.count());
    }

    // ------------------------------------------------- V1.1 旧逐条入口：只读

    /** 预览入口对四类输入全部受控拒绝（V1.1 §4.4）。 */
    public void testPreviewRejectsAllFourV11Cases()
    {
        assertRejected("缺 propertyId", 400, "MISSING_PROPERTY_ID",
                () -> service.preview(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, null)));
        assertRejected("小类目标", 422, "FILL_TARGET_NOT_GROUP",
                () -> service.preview(Fixtures.DOCUMENT_ID,
                        request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID)));
        assertRejected("大类目标（旧入口只读）", 422, "LEGACY_ENTRY_READ_ONLY",
                () -> service.preview(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, GROUP_ID)));
        assertRejected("未知目标", 422, "REQUIREMENT_UNKNOWN",
                () -> service.preview(Fixtures.DOCUMENT_ID,
                        request(Fixtures.DOCUMENT_ID, "CMP-REQ-9999")));
    }

    /** 保存入口对四类输入全部受控拒绝，且不追加版本行（旧追加式写入已停用）。 */
    public void testSaveRejectsAllFourV11Cases()
    {
        assertRejected("缺 propertyId", 400, "MISSING_PROPERTY_ID",
                () -> service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, null)));
        assertRejected("小类目标", 422, "FILL_TARGET_NOT_GROUP",
                () -> service.save(Fixtures.DOCUMENT_ID,
                        request(Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID)));
        assertRejected("大类目标（旧入口只读）", 422, "LEGACY_ENTRY_READ_ONLY",
                () -> service.save(Fixtures.DOCUMENT_ID, request(Fixtures.DOCUMENT_ID, GROUP_ID)));
        assertRejected("未知目标", 422, "REQUIREMENT_UNKNOWN",
                () -> service.save(Fixtures.DOCUMENT_ID,
                        request(Fixtures.DOCUMENT_ID, "CMP-REQ-9999")));
        assertEquals("旧写入路径不留下任何行", 0, valueMapper.allRows().size());
    }

    // ------------------------------------------------------ 历史版本回查（读取）

    /** 版本列表按 versionNo 降序；指定版本只返回该版本；不存在版本 404。 */
    public void testListDescendingByVersionAndSpecificVersion() throws Exception
    {
        // 直接播种历史行：v1 只含 S3（1 项），v2 含 S1+S2（3 项）
        valueMapper.insert(row(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, 1, "S3"));
        valueMapper.insert(row(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, 2, "S1", "S2"));

        List<PropertyValueView> all = service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID,
                Fixtures.REQUIREMENT_ID, null);
        assertEquals(2, all.size());
        assertEquals("降序：首行为 v2", 2, all.get(0).getVersionNo().intValue());
        assertEquals(1, all.get(1).getVersionNo().intValue());
        assertEquals("v2 装配项数来自落库 JSON", 2, all.get(0).getItemCount().intValue());
        assertEquals("v2 章节集合来自落库 JSON",
                java.util.Arrays.asList("S1", "S2"), all.get(0).getSectionIds());
        assertEquals(Fixtures.JOB_ID, all.get(0).getResult().getJobId());

        List<PropertyValueView> specific = service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID,
                Fixtures.REQUIREMENT_ID, 1);
        assertEquals(1, specific.size());
        assertEquals(1, specific.get(0).getVersionNo().intValue());
        assertEquals(1, specific.get(0).getItemCount().intValue());

        try
        {
            service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, 99);
            fail("不存在版本须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("VALUE_NOT_FOUND", expected.getErrorCode());
        }
    }

    /**
     * 跨文档读取拒绝：路由文档与对象 ID 不一致 → 404；行内 documentId 与路由不一致 → 404。
     */
    public void testListCrossDocumentRejected() throws Exception
    {
        CmpDocument other = Fixtures.storedDocument();
        other.setDocumentId(OTHER_DOCUMENT_ID);
        other.setSourceObjectKey(OTHER_DOCUMENT_ID + "/source.pdf");
        documentMapper.insert(other);

        // 对象 ID 与路由文档不一致：即使对象 ID 指向真实文档，也不得读出内容
        assertRejected("跨文档对象 ID", 404, "VALUE_NOT_FOUND",
                () -> service.list(OTHER_DOCUMENT_ID, Fixtures.DOCUMENT_ID,
                        Fixtures.REQUIREMENT_ID, null));

        // 行内 documentId 与路由文档不一致：精确版本 404，列表则整行过滤
        valueMapper.insert(row(Fixtures.DOCUMENT_ID, OTHER_DOCUMENT_ID, 1, "S1"));
        try
        {
            service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID, Fixtures.REQUIREMENT_ID, 1);
            fail("行内文档不一致须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("VALUE_NOT_FOUND", expected.getErrorCode());
        }
        List<PropertyValueView> filtered = service.list(Fixtures.DOCUMENT_ID, Fixtures.DOCUMENT_ID,
                Fixtures.REQUIREMENT_ID, null);
        assertEquals("其他文档的行不得出现在列表里", 0, filtered.size());
        assertEquals("读取路径不删除行", 1, valueMapper.count());
    }

    public void testListMissingFilterBadRequest()
    {
        try
        {
            service.list(Fixtures.DOCUMENT_ID, null, Fixtures.REQUIREMENT_ID, null);
            fail("缺 businessObjectId 须 400");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
            assertEquals("MISSING_FILTER", expected.getErrorCode());
        }
    }

    public void testListUnknownDocumentNotFound()
    {
        try
        {
            service.list("cmp-mvp-ffffffffffffffffffffffffffffffff", Fixtures.DOCUMENT_ID,
                    Fixtures.REQUIREMENT_ID, null);
            fail("未知文档须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("DOCUMENT_NOT_FOUND", expected.getErrorCode());
        }
    }

    // ------------------------------------------------------------------ 辅助

    /**
     * 直接播种一条历史版本行（替代已停用的 service.save 写入）。
     *
     * @param businessObjectId 行内业务对象（历史行可能早于"对象=文档"约束）
     * @param documentId       行内源文档
     * @param versionNo        版本号
     * @param resolvedSections 装配章节（每章节生成一个 text 项，决定 itemCount/sectionIds）
     */
    private CmpPropertyValue row(String businessObjectId, String documentId, int versionNo,
                                 String... resolvedSections)
    {
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", CmpPropertyValueService.VALUE_SCHEMA_VERSION_V2);
        value.put("businessObjectId", businessObjectId);
        value.put("propertyId", Fixtures.REQUIREMENT_ID);
        value.put("documentId", documentId);
        ObjectNode selection = CanonicalJson.obj();
        ArrayNode resolved = selection.putArray("resolvedSectionIds");
        for (String sectionId : resolvedSections)
        {
            resolved.add(sectionId);
        }
        value.set("selection", selection);
        ArrayNode items = value.putArray("items");
        for (String sectionId : resolvedSections)
        {
            ObjectNode item = items.addObject();
            item.put("blockId", "B-" + sectionId);
            item.put("sectionId", sectionId);
            item.put("type", "text");
            item.put("order", items.size() - 1);
        }

        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(businessObjectId);
        row.setPropertyId(Fixtures.REQUIREMENT_ID);
        row.setDocumentId(documentId);
        row.setVersionNo(versionNo);
        row.setResultRefJobId(Fixtures.JOB_ID);
        row.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        row.setManifestSha256(manifestSha);
        row.setIncludeDescendants(Boolean.TRUE);
        row.setCleared(0);
        row.setCreatedAt(new Date(1000L * versionNo));
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        return row;
    }
}
