package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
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
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * 正式条目绑定边界（V1.1）。
 *
 * <p>V1.1 后写入目标收敛为 9 个顶层大类（{@code CMP-G01..CMP-G09}），旧逐条入口
 * （{@code CmpPropertyValueService.preview/save}）停止写入：小类 → 422
 * {@code FILL_TARGET_NOT_GROUP}，大类 → 422 {@code LEGACY_ENTRY_READ_ONLY}，
 * 未知 → 422 {@code REQUIREMENT_UNKNOWN}，缺 propertyId → 400 {@code MISSING_PROPERTY_ID}。
 * 占用/版本冲突语义已迁到工作台保存路径（见 {@code CmpFillWorkspaceTest}），本类不再重复。</p>
 *
 * <p>读路径仍是本类重点，且**全部以直接种入的落库行为前提**（不再借助旧写入路径做 setup）：
 * 54 项概览计数、stale 不计入、v1 历史不计入但可读、历史版本可定位、跨文档读取隔离、
 * 来源可用性判定。断言均为持久化结果或明确错误码。</p>
 */
public class CmpRequirementBindingTest extends TestCase
{
    private static final String DOC_A = Fixtures.DOCUMENT_ID;
    private static final String DOC_B = "cmp-mvp-ffffffffffffffffffffffffffffff";
    /** 9 个可写大类之一（旧入口也只读）。 */
    private static final String GROUP_TARGET = "CMP-G01";

    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeCmpPropertyValueMapper valueMapper;
    private FakeObjectStorage storage;
    private CmpResultService resultService;
    private CmpPropertyValueService service;
    private CmpRequirementOverviewService overview;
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
        service = new CmpPropertyValueService(documentMapper, parseJobMapper, valueMapper, resultService);
        overview = new CmpRequirementOverviewService(documentMapper, parseJobMapper, valueMapper,
                new CmpRequirementCatalog(), resultService);
    }

    private static PropertyValueRequest request(String businessObjectId, String propertyId,
                                                ResultIdentity identity)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        request.setPropertyId(propertyId);
        request.setBusinessObjectId(businessObjectId);
        request.setResultIdentity(identity);
        request.setSectionIds(Collections.singletonList("S1"));
        request.setIncludeDescendants(false);
        return request;
    }

    private ResultIdentity goodIdentity()
    {
        return Fixtures.resultIdentity(manifestSha);
    }

    /** 断言调用被 V1.1 拒绝：错误码、HTTP 状态与"零新增行"。 */
    private void assertLegacyEntryRejected(int httpStatus, String errorCode, LegacyCall call)
            throws Exception
    {
        int before = valueMapper.count();
        try
        {
            call.run();
            fail("V1.1 旧逐条入口不得再写入：" + errorCode);
        }
        catch (CmpException expected)
        {
            assertEquals(errorCode, expected.getErrorCode());
            assertEquals(httpStatus, expected.getHttpStatus());
        }
        assertEquals("拒绝必须零新增行", before, valueMapper.count());
    }

    /** 旧逐条入口调用（preview/save），供拒绝断言复用。 */
    private interface LegacyCall
    {
        void run() throws Exception;
    }

    // ================================================================ V1.1 写入目标拒绝

    /**
     * 旧入口预览 + 小类目标 → 422 FILL_TARGET_NOT_GROUP。
     *
     * <p>旧"按章节装配 + 去重 + 排序"预览不再由本入口提供，因此原先针对预览内容的断言
     * （章节展开、块去重、order 升序）整体退役。</p>
     */
    public void testPreviewRejectsLeafFillTarget() throws Exception
    {
        assertLegacyEntryRejected(422, CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, () ->
                service.preview(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity())));
    }

    /**
     * 旧入口保存 + 小类目标 → 422 FILL_TARGET_NOT_GROUP。
     *
     * <p>请求里仍带 resultId（旧"指定任务"写法）也不行：入口先于结果身份校验关闭，
     * 旧 resultId 分支与锁窗口/事务代理/追加版本等写语义都不再可达。</p>
     */
    public void testSaveRejectsLeafFillTarget() throws Exception
    {
        PropertyValueRequest req = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        req.setResultId(Fixtures.JOB_ID);
        assertLegacyEntryRejected(422, CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, () ->
                service.save(DOC_A, req));
    }

    /** 旧入口预览 + 大类目标 → 422 LEGACY_ENTRY_READ_ONLY（大类可在目录内，但本入口只读）。 */
    public void testPreviewRejectsGroupTargetAsReadOnly() throws Exception
    {
        assertLegacyEntryRejected(422, "LEGACY_ENTRY_READ_ONLY", () ->
                service.preview(DOC_A, request(DOC_A, GROUP_TARGET, goodIdentity())));
    }

    /**
     * 旧入口保存 + 大类目标 → 422 LEGACY_ENTRY_READ_ONLY。
     *
     * <p>旧入口的"声明共享"开关同样不能产生写入；共享/占用写入只能走工作台。</p>
     */
    public void testSaveRejectsGroupTargetAsReadOnly() throws Exception
    {
        PropertyValueRequest req = request(DOC_A, GROUP_TARGET, goodIdentity());
        req.setSharedReferences(true);
        assertLegacyEntryRejected(422, "LEGACY_ENTRY_READ_ONLY", () -> service.save(DOC_A, req));
    }

    /** 目录外目标（含演示时代的 PROP-*）→ 422 REQUIREMENT_UNKNOWN，不落库。 */
    public void testSaveRejectsUnknownTarget() throws Exception
    {
        assertLegacyEntryRejected(422, "REQUIREMENT_UNKNOWN", () ->
                service.save(DOC_A, request(DOC_A, "CMP-REQ-0099", goodIdentity())));
        assertLegacyEntryRejected(422, "REQUIREMENT_UNKNOWN", () ->
                service.save(DOC_A, request(DOC_A, "PROP-TITLE", goodIdentity())));
    }

    /**
     * 请求形状错误仍按 400 拒绝：空请求体 → INVALID_REQUEST；空白 propertyId →
     * MISSING_PROPERTY_ID（不再出现"空值保存被拒"的 EMPTY_VALUE 语义，入口已不可写）。
     */
    public void testLegacyEntryRejectsMalformedRequest() throws Exception
    {
        assertLegacyEntryRejected(400, "INVALID_REQUEST", () -> service.save(DOC_A, null));
        assertLegacyEntryRejected(400, "MISSING_PROPERTY_ID", () ->
                service.preview(DOC_A, request(DOC_A, "   ", goodIdentity())));
    }

    // ================================================================ 读路径：概览与进度

    /** 种入一条 v2 正式行后：概览 1/54、条目带 latestValueId/versionNo/state，54 项一次返回。 */
    public void testOverviewCountsSeededV2Row() throws Exception
    {
        ObjectNode before = overview.overview(DOC_A);
        assertEquals("初始无正式值", 0, before.path("savedCount").asInt());
        assertEquals(54, before.path("totalCount").asInt());

        CmpPropertyValue row = seedV2Row(Fixtures.REQUIREMENT_ID, 1, Arrays.asList("B1", "B2"));

        ObjectNode after = overview.overview(DOC_A);
        assertEquals("已保存 1/54", 1, after.path("savedCount").asInt());
        assertEquals(54, after.path("totalCount").asInt());
        int items = 0;
        for (JsonNode group : after.path("groups"))
        {
            items += group.path("items").size();
        }
        assertEquals("一次返回 54 项", 54, items);

        JsonNode item = overviewItem(after, Fixtures.REQUIREMENT_ID);
        assertNotNull(item);
        assertEquals(row.getId().longValue(), item.path("latestValueId").asLong());
        assertEquals(1, item.path("versionNo").asInt());
        assertEquals("cmp-property-value-2", item.path("schemaVersion").asText());
        assertEquals(CmpRequirementOverviewService.STATE_SAVED, item.path("state").asText());

        // 精确读取：内容计数、非 legacy、来源可定位（任务行三元组全等）
        PropertyValueView view = overview.exactValue(DOC_A, row.getId());
        assertEquals(2, view.getItemCount().intValue());
        assertFalse("v2 不是 legacy", Boolean.TRUE.equals(view.getLegacy()));
        assertEquals(Boolean.TRUE, view.getSourceAvailable());
        assertEquals(Fixtures.JOB_ID, view.getResult().getJobId());
        assertEquals(manifestSha, view.getResult().getManifestSha256());
    }

    /** 同一条目多版本只计 1 项，最新版本生效。 */
    public void testProgressCountsVersionsOnce() throws Exception
    {
        seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B4"));
        seedV2Row(Fixtures.REQUIREMENT_ID, 2, Arrays.asList("B1", "B2"));

        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("同一条目多版本只计 1 项", 1, bundle.path("savedCount").asInt());
        assertEquals(54, bundle.path("totalCount").asInt());
        assertEquals("最新版本生效", 2,
                overviewItem(bundle, Fixtures.REQUIREMENT_ID).path("versionNo").asInt());
    }

    /** 两个条目各 1 项 → 2/54（计数按条目而非版本/行数）。 */
    public void testProgressCountsDistinctItems() throws Exception
    {
        seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B1"));
        seedV2Row(Fixtures.REQUIREMENT_ID_2, 1, Collections.singletonList("B2"));

        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("2 个条目各 1 项", 2, bundle.path("savedCount").asInt());
        assertEquals(54, bundle.path("totalCount").asInt());
    }

    /** 来源版本待核对（任务 resultRef 已换）→ SOURCE_VERSION_STALE，不计入 savedCount。 */
    public void testStaleValueNotCountedAsSaved() throws Exception
    {
        seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B1"));
        assertEquals(1, overview.overview(DOC_A).path("savedCount").asInt());

        // 模拟"保存后又出现新结果"：把任务行的 resultRef 指向另一个 manifest
        CmpParseJob job = parseJobMapper.selectByCmpJobId(Fixtures.succeededJob("x").getCmpJobId());
        job.setResultManifestSha256(String.join("", Collections.nCopies(64, "b")));
        parseJobMapper.updateSyncResult(job);

        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("stale 不得计入已保存", 0, bundle.path("savedCount").asInt());
        assertEquals(CmpRequirementOverviewService.STATE_SOURCE_STALE,
                overviewItem(bundle, Fixtures.REQUIREMENT_ID).path("state").asText());
    }

    /** v1 演示历史行不计入正式 54 项进度，但仍可按行读出并标记 legacy。 */
    public void testLegacyV1RowNotCounted() throws Exception
    {
        CmpPropertyValue legacy = new CmpPropertyValue();
        legacy.setBusinessObjectId("BO-DEMO-1");
        legacy.setPropertyId("PROP-DEMO-SCOPE");
        legacy.setDocumentId(DOC_A);
        legacy.setResultRefJobId(Fixtures.JOB_ID);
        legacy.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        legacy.setManifestSha256(manifestSha);
        legacy.setSectionIdsJson("[\"S1\"]");
        legacy.setIncludeDescendants(false);
        legacy.setValueJson("{\"schemaVersion\":\"cmp-property-value-1\",\"items\":[]}");
        legacy.setValueSha256(CmpIds.sha256Hex("{}".getBytes()));
        legacy.setVersionNo(1);
        legacy.setCreatedAt(new Date());
        valueMapper.insert(legacy);

        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("v1 不计入进度", 0, bundle.path("savedCount").asInt());
        assertTrue("v1 标记为 legacy",
                overview.exactValue(DOC_A, legacy.getId()).getLegacy());
    }

    /** 概览在文档无正式结果时仍可用（resultIdentity 为空，计数照常）。 */
    public void testOverviewWithoutPublishedResult() throws Exception
    {
        CmpDocument other = Fixtures.storedDocument();
        other.setDocumentId(DOC_B);
        other.setSourceObjectKey(DOC_B + "/source.pdf");
        documentMapper.insert(other);
        ObjectNode bundle = overview.overview(DOC_B);
        assertEquals(0, bundle.path("savedCount").asInt());
        assertEquals(54, bundle.path("totalCount").asInt());
        assertTrue(bundle.path("resultIdentity").isNull());
    }

    /** 目录接口不含文档业务对象 ID。 */
    public void testCatalogHasNoObjectId()
    {
        assertFalse(overview.catalog().toString().contains("businessObjectId"));
    }

    // ================================================================ 读路径：历史版本与跨文档

    /** 历史版本可定位：列表版本降序、指定版本读取、精确版本内容与出处一致。 */
    public void testHistoryVersionsReadable() throws Exception
    {
        CmpPropertyValue v1 = seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B4"));
        CmpPropertyValue v2 = seedV2Row(Fixtures.REQUIREMENT_ID, 2, Arrays.asList("B1", "B2"));
        assertEquals("追加新行，旧行保留", 2, valueMapper.count());

        List<PropertyValueView> history = service.list(DOC_A, DOC_A, Fixtures.REQUIREMENT_ID, null);
        assertEquals(2, history.size());
        assertEquals("版本降序", 2, history.get(0).getVersionNo().intValue());
        assertEquals(1, history.get(1).getVersionNo().intValue());

        PropertyValueView reload1 = overview.exactValue(DOC_A, v1.getId());
        PropertyValueView reload2 = overview.exactValue(DOC_A, v2.getId());
        assertEquals(v1.getValueSha256(), reload1.getValueSha256());
        assertEquals(v2.getValueSha256(), reload2.getValueSha256());
        assertEquals(1, reload1.getVersionNo().intValue());
        assertEquals(1, reload1.getItemCount().intValue());
        assertEquals(2, reload2.getItemCount().intValue());
        assertEquals(Fixtures.JOB_ID, reload2.getResult().getJobId());
        assertEquals(manifestSha, reload2.getResult().getManifestSha256());

        PropertyValueView specific = service.list(DOC_A, DOC_A, Fixtures.REQUIREMENT_ID, 2).get(0);
        assertEquals(2, specific.getVersionNo().intValue());
        assertEquals(v2.getValueSha256(), specific.getValueSha256());
    }

    /** 用文档 A 的 valueId 走文档 B 的精确读取 → 404（不泄露跨文档存在性）。 */
    public void testCrossDocumentValueIdRejected() throws Exception
    {
        CmpPropertyValue row = seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B1"));
        try
        {
            overview.exactValue(DOC_B, row.getId());
            fail("跨文档 valueId 必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("VALUE_NOT_FOUND", expected.getErrorCode());
            assertEquals(404, expected.getHttpStatus());
        }
        // 本文档读取正常
        assertNotNull(overview.exactValue(DOC_A, row.getId()));
    }

    /** 旧列表接口不得跨文档读取（路由文档 + 他文档对象 ID → 404）。 */
    public void testListIsScopedToDocument() throws Exception
    {
        // 文档 B 必须真实存在，否则先撞 DOCUMENT_NOT_FOUND，测不到跨文档读取
        CmpDocument docB = Fixtures.storedDocument();
        docB.setDocumentId(DOC_B);
        docB.setSourceObjectKey(DOC_B + "/source.pdf");
        documentMapper.insert(docB);
        seedV2Row(Fixtures.REQUIREMENT_ID, 1, Collections.singletonList("B1"));
        try
        {
            service.list(DOC_B, DOC_A, Fixtures.REQUIREMENT_ID, null);
            fail("跨文档对象 ID 必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("VALUE_NOT_FOUND", expected.getErrorCode());
        }
        // 同文档正常
        assertEquals(1, service.list(DOC_A, DOC_A, Fixtures.REQUIREMENT_ID, null).size());
    }

    // ================================================================ 读路径：来源可用性

    /**
     * 来源字段齐全但指向不存在任务 → 明确不可回查（状态与资产入口一致）；
     * 对照正例为直接种入的可定位行。
     */
    public void testDanglingSourceFieldsAreNotSourceAvailable() throws Exception
    {
        String ghostSha = String.join("", Collections.nCopies(64, "d"));
        CmpPropertyValue dangling = seedV2Row(Fixtures.REQUIREMENT_ID, 1,
                Collections.singletonList("B1"), "pj-gone-ghost", 9, ghostSha);

        assertEquals("字段齐全但任务不存在 → 不可回查", Boolean.FALSE,
                overview.exactValue(DOC_A, dangling.getId()).getSourceAvailable());
        try
        {
            overview.requireValueForAsset(DOC_A, dangling.getId());
            fail("指向不存在任务的来源不得回查资产");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.UNAVAILABLE, expected.getErrorCode());
        }

        // 对照正例：来源三元组可定位的落库行仍可回查
        CmpPropertyValue good = seedV2Row(Fixtures.REQUIREMENT_ID_2, 1,
                Collections.singletonList("B3"));
        assertEquals(Boolean.TRUE, overview.exactValue(DOC_A, good.getId()).getSourceAvailable());
    }

    /** v1 行缺定位信息时必须标记 sourceAvailable=false。 */
    public void testLegacyValueWithoutLocatorIsNotSourceAvailable() throws Exception
    {
        CmpPropertyValue legacy = new CmpPropertyValue();
        legacy.setBusinessObjectId("BO-DEMO-1");
        legacy.setPropertyId("PROP-DEMO-SCOPE");
        legacy.setDocumentId(DOC_A);
        legacy.setSectionIdsJson("[\"S1\"]");
        legacy.setIncludeDescendants(false);
        legacy.setValueJson("{\"schemaVersion\":\"cmp-property-value-1\",\"items\":[]}");
        legacy.setValueSha256(CmpIds.sha256Hex("{}".getBytes()));
        legacy.setVersionNo(1);
        legacy.setCreatedAt(new Date());
        // 不设置 jobId/attemptNo/manifestSha256
        valueMapper.insert(legacy);

        PropertyValueView view = overview.exactValue(DOC_A, legacy.getId());
        assertEquals("必须标记为 v1", Boolean.TRUE, view.getLegacy());
        assertEquals("缺定位信息 → 不可回查", Boolean.FALSE, view.getSourceAvailable());
    }

    /** 有完整定位信息的 v1 行仍可回查。 */
    public void testLegacyValueWithLocatorIsSourceAvailable() throws Exception
    {
        CmpPropertyValue legacy = new CmpPropertyValue();
        legacy.setBusinessObjectId("BO-DEMO-1");
        legacy.setPropertyId("PROP-DEMO-SCOPE");
        legacy.setDocumentId(DOC_A);
        legacy.setResultRefJobId(Fixtures.JOB_ID);
        legacy.setResultRefAttemptNo(Fixtures.ATTEMPT_NO);
        legacy.setManifestSha256(manifestSha);
        legacy.setSectionIdsJson("[\"S1\"]");
        legacy.setIncludeDescendants(false);
        legacy.setValueJson("{\"schemaVersion\":\"cmp-property-value-1\",\"items\":[]}");
        legacy.setValueSha256(CmpIds.sha256Hex("{}".getBytes()));
        legacy.setVersionNo(1);
        legacy.setCreatedAt(new Date());
        valueMapper.insert(legacy);

        PropertyValueView view = overview.exactValue(DOC_A, legacy.getId());
        assertEquals(Boolean.TRUE, view.getSourceAvailable());
    }

    // ================================================================ 夹具

    /**
     * 直接种入一条 v2 形态的正式行（绕过已关闭的旧写入路径）：
     * {@code items[].blockId}、完整 resultRef（jobId/attemptNo/manifestSha256）与 version_no。
     */
    private CmpPropertyValue seedV2Row(String propertyId, int versionNo, List<String> blockIds)
    {
        return seedV2Row(propertyId, versionNo, blockIds, Fixtures.JOB_ID, Fixtures.ATTEMPT_NO,
                manifestSha);
    }

    private CmpPropertyValue seedV2Row(String propertyId, int versionNo, List<String> blockIds,
                                       String jobId, int attemptNo, String manifestSha256)
    {
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        value.put("businessObjectId", DOC_A);
        value.put("propertyId", propertyId);
        value.put("documentId", DOC_A);
        ObjectNode selection = value.putObject("selection");
        selection.putArray("sectionIds").add("S1");
        selection.putArray("resolvedSectionIds").add("S1");
        selection.put("includeDescendants", false);
        com.fasterxml.jackson.databind.node.ArrayNode items = value.putArray("items");
        for (int i = 0; i < blockIds.size(); i++)
        {
            ObjectNode item = items.addObject();
            item.put("blockId", blockIds.get(i));
            item.put("type", "text");
            item.put("order", i);
            item.put("sectionId", "S1");
            item.put("page", 1);
            item.set("bbox", CanonicalJson.mapper().createArrayNode().add(0).add(0).add(100).add(50));
        }

        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(DOC_A);
        row.setPropertyId(propertyId);
        row.setDocumentId(DOC_A);
        row.setResultRefJobId(jobId);
        row.setResultRefAttemptNo(attemptNo);
        row.setManifestSha256(manifestSha256);
        row.setSectionIdsJson("[\"S1\"]");
        row.setIncludeDescendants(false);
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(versionNo);
        row.setCreatedAt(new Date());
        valueMapper.insert(row);
        return valueMapper.selectById(row.getId());
    }

    /** 在概览响应中定位某条目的最新值摘要；不存在返回 null。 */
    private static JsonNode overviewItem(ObjectNode bundle, String propertyId)
    {
        for (JsonNode group : bundle.path("groups"))
        {
            for (JsonNode item : group.path("items"))
            {
                if (propertyId.equals(item.path("propertyId").asText()))
                {
                    return item;
                }
            }
        }
        return null;
    }
}
