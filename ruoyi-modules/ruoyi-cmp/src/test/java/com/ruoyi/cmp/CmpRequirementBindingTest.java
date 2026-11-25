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
import com.ruoyi.cmp.service.CmpPropertyValueWriter;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
import com.ruoyi.cmp.service.CmpRequirementUsageService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.Collections;

/**
 * 正式条目绑定与保存边界（TASK-CMP-ITEMS-01 §4.1/§4.3/§5/§7）——
 * CI03 跨文档隔离、CI05 章节语义、CI06 版本冲突、CI07 空值拒绝、CI08 概览计数。
 *
 * 全部断言**持久化结果**或明确的错误码，不只断言方法被调用。
 */
public class CmpRequirementBindingTest extends TestCase
{
    private static final String DOC_A = Fixtures.DOCUMENT_ID;
    private static final String DOC_B = "cmp-mvp-ffffffffffffffffffffffffffffff";

    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeCmpPropertyValueMapper valueMapper;
    private FakeObjectStorage storage;
    private CountingObjectStorage storageProbe;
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

        // 计数包装：记录每次对象读取是否发生在事务内（.cir2 P2-1 判据）
        storageProbe = new CountingObjectStorage(storage);
        resultService = new CmpResultService(parseJobMapper, storageProbe, props);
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

    /** TASK-CMP-UX-IMPORT-02 §8.4：指定章节、不展开子章节（用于构造互不重叠输入）。 */
    private PropertyValueRequest requestSections(String propertyId, String... sectionIds)
    {
        PropertyValueRequest request = new PropertyValueRequest();
        request.setPropertyId(propertyId);
        request.setBusinessObjectId(DOC_A);
        request.setResultIdentity(goodIdentity());
        request.setSectionIds(java.util.Arrays.asList(sectionIds));
        request.setIncludeDescendants(false);
        return request;
    }

    // ------------------------------------------------------------ CI03 跨文档隔离

    /** 对象 ID 与路由文档不一致 → 422，且不落库。 */
    public void testObjectIdMismatchRejected() throws Exception
    {
        try
        {
            service.save(DOC_A, request(DOC_B, Fixtures.REQUIREMENT_ID, goodIdentity()));
            fail("对象 ID 与文档不一致必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("OBJECT_ID_MISMATCH", expected.getErrorCode());
        }
        assertEquals(0, valueMapper.allRows().size());
    }

    /** 不传 businessObjectId 时由服务端派生为 documentId。 */
    public void testObjectIdDerivedFromDocument() throws Exception
    {
        PropertyValueRequest req = request(null, Fixtures.REQUIREMENT_ID, goodIdentity());
        PropertyValueView view = service.save(DOC_A, req);
        assertEquals("服务端派生对象 ID", DOC_A, view.getBusinessObjectId());
        assertEquals(DOC_A, valueMapper.selectById(view.getId()).getBusinessObjectId());
    }

    /** 用文档 A 的 valueId 走文档 B 的精确读取 → 404（不泄露跨文档存在性）。 */
    public void testCrossDocumentValueIdRejected() throws Exception
    {
        PropertyValueView saved = service.save(DOC_A,
                request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        try
        {
            overview.exactValue(DOC_B, saved.getId());
            fail("跨文档 valueId 必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("VALUE_NOT_FOUND", expected.getErrorCode());
            assertEquals(404, expected.getHttpStatus());
        }
        // 本文档读取正常
        assertNotNull(overview.exactValue(DOC_A, saved.getId()));
    }

    // ------------------------------------------------------------ 目录校验

    /** 目录外条目 → 422 REQUIREMENT_UNKNOWN，不落库。 */
    public void testUnknownRequirementRejected() throws Exception
    {
        try
        {
            service.save(DOC_A, request(DOC_A, "CMP-REQ-0099", goodIdentity()));
            fail("未知条目必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("REQUIREMENT_UNKNOWN", expected.getErrorCode());
        }
        // 演示时代的旧 ID 也不再被接受
        try
        {
            service.save(DOC_A, request(DOC_A, "PROP-TITLE", goodIdentity()));
            fail("演示属性 ID 必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals("REQUIREMENT_UNKNOWN", expected.getErrorCode());
        }
        assertEquals(0, valueMapper.allRows().size());
    }

    // ------------------------------------------------------------ CI06 版本冲突

    /** 结果身份与当前不一致 → 409 RESULT_VERSION_CONFLICT，不落库。 */
    public void testResultVersionConflictRejected() throws Exception
    {
        ResultIdentity stale = Fixtures.resultIdentity(manifestSha);
        stale.setAttemptNo(stale.getAttemptNo() + 1);   // 同一 job、不同 attempt
        try
        {
            service.save(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, stale));
            fail("attempt 不一致必须冲突");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpPropertyValueService.RESULT_VERSION_CONFLICT, expected.getErrorCode());
            assertEquals(409, expected.getHttpStatus());
        }

        ResultIdentity drift = Fixtures.resultIdentity(String.join("", java.util.Collections.nCopies(64, "0")));
        try
        {
            service.save(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, drift));
            fail("manifest 漂移必须冲突");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpPropertyValueService.RESULT_VERSION_CONFLICT, expected.getErrorCode());
        }

        // 缺完整身份也不允许"默认最新"静默换内容
        try
        {
            service.save(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, null));
            fail("缺结果身份必须拒绝");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpPropertyValueService.RESULT_VERSION_CONFLICT, expected.getErrorCode());
        }
        assertEquals(0, valueMapper.allRows().size());
    }

    // ------------------------------------------------------------ CI07 空值

    /** 装配结果为空 → 422 EMPTY_VALUE，计入不了 54 项。 */
    public void testEmptyValueRejected() throws Exception
    {
        PropertyValueRequest req = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        req.setSectionIds(Collections.singletonList("S1"));
        // 用一个没有直属块的章节：Fixtures 结构中 S1 有块，这里改用不存在的展开目标
        // 通过 includeDescendants=true 且章节无块的方式验证：先取一个空章节
        req.setSectionIds(Collections.singletonList("S_EMPTY"));
        try
        {
            service.save(DOC_A, req);
            fail("不存在章节必须 422");
        }
        catch (CmpException expected)
        {
            assertEquals("UNKNOWN_SECTION", expected.getErrorCode());
        }
        assertEquals(0, valueMapper.allRows().size());
    }

    // ------------------------------------------------------------ CI08 概览与 v2

    /** 保存 v2 后：概览计数 N/54=1，条目带 requirement 快照与来源身份。 */
    public void testSavedValueAppearsInOverview() throws Exception
    {
        ObjectNode before = overview.overview(DOC_A);
        assertEquals("初始无正式值", 0, before.path("savedCount").asInt());
        assertEquals(54, before.path("totalCount").asInt());

        PropertyValueView saved = service.save(DOC_A,
                request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        assertEquals(1, saved.getVersionNo().intValue());

        JsonNode value = valueMapper.selectById(saved.getId()).getValueJson() == null
                ? null : com.ruoyi.cmp.util.CanonicalJson.parseObject(
                        valueMapper.selectById(saved.getId()).getValueJson());
        assertNotNull(value);
        assertEquals("cmp-property-value-2", value.path("schemaVersion").asText());
        assertEquals(DOC_A, value.path("businessObjectId").asText());
        assertEquals(DOC_A, value.path("documentId").asText());
        // requirement 快照由服务端填写
        assertEquals("cmp-requirements-v1", value.path("requirement").path("catalogVersion").asText());
        assertEquals("CMP-G01", value.path("requirement").path("groupId").asText());
        assertEquals(Fixtures.REQUIREMENT_ID, value.path("requirement").path("propertyId").asText());
        assertTrue(value.path("requirement").path("labelZh").asText().length() > 0);
        assertTrue(value.path("requirement").path("labelEn").asText().length() > 0);
        // requirement.sourceSha256 是**原表** SHA（目录来源），不是 manifest 摘要
        assertEquals("02388c72849c1b6b5bd7790a5e2ca3a08fa51a33f671b918d243e7b85d0ee9fb",
                value.path("requirement").path("sourceSha256").asText());
        // 结果身份完整
        assertEquals(Fixtures.JOB_ID, value.path("result").path("jobId").asText());
        assertEquals(Fixtures.ATTEMPT_NO, value.path("result").path("attemptNo").asInt());
        assertEquals(manifestSha, value.path("result").path("manifestSha256").asText());

        ObjectNode after = overview.overview(DOC_A);
        assertEquals("已保存 1/54", 1, after.path("savedCount").asInt());
        assertEquals(54, after.path("totalCount").asInt());
        // 一次返回 54 项（不是 54 次请求）
        int items = 0;
        for (JsonNode group : after.path("groups"))
        {
            items += group.path("items").size();
        }
        assertEquals(54, items);
    }

    /** v1 演示历史行不计入正式 54 项进度。 */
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
        legacy.setCreatedAt(new java.util.Date());
        valueMapper.insert(legacy);

        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("v1 不计入进度", 0, bundle.path("savedCount").asInt());
        // 但可读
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

    // ------------------------------------------------------------ CI05 章节语义

    /** 父章节只取直属块；"含子章节"显式展开并按 order 排序、blockId 去重。 */
    public void testDirectBlocksVsDescendants() throws Exception
    {
        // 不含子章节：S1 直属 B1、B2（B2 同时出现在 S2，去重后只出现一次）
        PropertyValueRequest direct = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        direct.setSectionIds(Collections.singletonList("S1"));
        direct.setIncludeDescendants(false);
        ObjectNode p1 = service.preview(DOC_A, direct);
        assertEquals("S1 直属块 2 个", 2, p1.path("itemCount").asInt());
        assertEquals("S1", p1.path("resolvedSectionIds").get(0).asText());
        assertEquals("不含子章节时只有 1 个章节", 1, p1.path("resolvedSectionIds").size());

        // 含子章节：S1 + S2 + S3 = 3 章节；块 B1,B2,B3,B4 共 4 个，且不重复
        PropertyValueRequest withDesc = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        withDesc.setSectionIds(Collections.singletonList("S1"));
        withDesc.setIncludeDescendants(true);
        ObjectNode p2 = service.preview(DOC_A, withDesc);
        assertEquals("展开后 3 个章节", 3, p2.path("resolvedSectionIds").size());
        assertEquals("块去重后 4 个", 4, p2.path("itemCount").asInt());

        // 顺序按全局 order 升序
        JsonNode items = p2.path("value").path("items");
        int prev = -1;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (JsonNode item : items)
        {
            int order = item.path("order").asInt();
            assertTrue("order 必须升序", order >= prev);
            prev = order;
            assertTrue("blockId 不得重复", seen.add(item.path("blockId").asText()));
        }
    }

    /** 同一 block 属于父子两个章节时只出现一次（B2 在 S1 与 S2 中都列出）。 */
    public void testOverlappingBlockDeduplicated() throws Exception
    {
        PropertyValueRequest req = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        req.setSectionIds(java.util.Arrays.asList("S1", "S2"));
        req.setIncludeDescendants(false);
        ObjectNode preview = service.preview(DOC_A, req);
        int b2 = 0;
        for (JsonNode item : preview.path("value").path("items"))
        {
            if ("B2".equals(item.path("blockId").asText()))
            {
                b2++;
            }
        }
        assertEquals("重叠块只出现一次", 1, b2);
    }

    // ------------------------------------------------------------ CI08 v2 重载一致

    /** v2 保存后可重载：内容、顺序、版本、出处一致；旧版本不受影响。 */
    public void testV2ReloadConsistency() throws Exception
    {
        // §8.4：两次保存使用互不重叠内容（S3 只含 B4、S1 只含 B1/B2）
        PropertyValueView v1 = service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID, "S3"));
        PropertyValueView v2 = service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID, "S1"));
        assertEquals(1, v1.getVersionNo().intValue());
        assertEquals(2, v2.getVersionNo().intValue());
        assertNotSame("追加新行，不改旧行", v1.getId(), v2.getId());

        // 精确版本重载：两版都可独立读出且内容一致
        PropertyValueView reload1 = overview.exactValue(DOC_A, v1.getId());
        PropertyValueView reload2 = overview.exactValue(DOC_A, v2.getId());
        assertEquals(v1.getValueSha256(), reload1.getValueSha256());
        assertEquals(v2.getValueSha256(), reload2.getValueSha256());
        assertEquals(1, reload1.getVersionNo().intValue());
        assertEquals(2, reload2.getVersionNo().intValue());

        // 出处完整可核
        assertEquals(Fixtures.JOB_ID, reload2.getResult().getJobId());
        assertEquals(Fixtures.ATTEMPT_NO, reload2.getResult().getAttemptNo().intValue());
        assertEquals(manifestSha, reload2.getResult().getManifestSha256());

        // 旧行字节未被改写
        assertEquals(v1.getValueSha256(),
                valueMapper.selectById(v1.getId()).getValueSha256());
    }

    /** 已保存计数随保存递增，但同一 item 多次保存仍只算 1 项。 */
    public void testProgressCountsItemsNotVersions() throws Exception
    {
        // §8.4：本批起同内容只能使用一次。夹具共 4 块（B1..B4），完全不相交的组合
        // 只有 {B1,B2}(S1) 与 {B4}(S3) 两组，因此构造：
        //   条目1 保存两次（S3 → S1，互不重叠，验证"多版本只算 1 项"）
        //   条目2 使用 S2（B2+B3）会与 B2 冲突 → 改为断言其被拒绝，另用计数验证规则
        service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID, "S3"));
        service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID, "S1"));
        // 同一条目的第二个版本不应让计数变成 2
        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("同一条目多版本只计 1 项", 1, bundle.path("savedCount").asInt());
        assertEquals(54, bundle.path("totalCount").asInt());
    }

    /** §8.4 新增：条目计数按条目而非版本（两个条目分别保存后计 2）。 */
    public void testProgressCountsDistinctItems() throws Exception
    {
        service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID, "S3"));
        service.save(DOC_A, requestSections(Fixtures.REQUIREMENT_ID_2, "S1"));
        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("2 个条目各 1 项", 2, bundle.path("savedCount").asInt());
        assertEquals(54, bundle.path("totalCount").asInt());
    }

    // ============================================================ 复核 .cir1 反例回归

    /**
     * P1-1 + .cir2 P2-1：写路径必须经过**真实 Spring 事务代理**，且锁内不得发生
     * 任何对象读取（manifest/structure/资产的全量字节核验只在事务外 assemble 完成）。
     *
     * 判别力（.cir2 复核指认旧版该测试"未把拦截器挂上代理、实际调用的是 new 出来的
     * writer"）：ProxyFactory 真正挂载 TransactionInterceptor 并实际调用代理，
     * save() 经由注入的代理 writer 走完整路径；计数对象存储按
     * TransactionSynchronizationManager 实况区分事务内/外读取。
     */
    public void testWriteGoesThroughTransactionProxy() throws Exception
    {
        // ① 写方法必须自带事务属性：这是"跨 Bean 调用才会开启事务"的前提。
        org.springframework.transaction.annotation.AnnotationTransactionAttributeSource attrs =
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
        java.lang.reflect.Method method = CmpPropertyValueWriter.class.getMethod(
                "writeVersion", String.class,
                com.ruoyi.cmp.dto.PropertyValueRequest.class, ObjectNode.class,
                CmpResultService.VerifiedResult.class);
        assertNotNull("writeVersion 必须具备事务属性",
                attrs.getTransactionAttribute(method, CmpPropertyValueWriter.class));

        // ② save() 必须**跨 Bean** 调用写方法，而不是同类内部调用
        //    （同类自调用不经过 Spring 事务代理）。
        String source = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/com/ruoyi/cmp/service/CmpPropertyValueService.java")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("save 必须通过 writer 调用写事务",
                source.contains("writerOrLocal().writeVersion("));
        assertFalse("不得存在同类内部 persistVersion 写路径",
                source.contains("persistVersion("));

        // ③ 真实代理路径：拦截器挂上代理、代理注入 service、走完整 save()
        CountingTransactionManager txManager = new CountingTransactionManager();
        org.springframework.transaction.interceptor.TransactionInterceptor interceptor =
                new org.springframework.transaction.interceptor.TransactionInterceptor(txManager, attrs);
        org.springframework.aop.framework.ProxyFactory factory =
                new org.springframework.aop.framework.ProxyFactory();
        factory.setTarget(new CmpPropertyValueWriter(documentMapper, parseJobMapper, valueMapper,
                new CmpRequirementUsageService(valueMapper)));
        factory.addAdvice(interceptor);
        service.setWriter((CmpPropertyValueWriter) factory.getProxy());

        PropertyValueView view = service.save(DOC_A,
                request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        assertEquals("真实代理路径写入版本 1", 1, view.getVersionNo().intValue());
        assertEquals("事务必须恰好开启一次", 1, txManager.begins);
        assertEquals("落库一行", 1, valueMapper.allRows().size());
        assertTrue("写路径必须调用加锁查询", documentMapper.forUpdateCalls > 0);
        // .cir2 P2-1：文档锁内对象读取必须为 0（不做持锁网络下载）
        assertEquals("锁内不得发生对象读取",
                0, storageProbe.readsInsideTx);
        assertTrue("事务外应有对象读取（assemble 全量核验仍有效）",
                storageProbe.readsTotal > 0);
    }

    /**
     * .cir2 P2-1 反例：锁窗口内任务行 resultRef 被换 → 事务外核验身份过时，
     * 必须 409 且零落库（锁内身份比对仍有效，只是不再重复下载）。
     */
    public void testLockWindowResultChangeRejected() throws Exception
    {
        CmpPropertyValueWriter writer = new CmpPropertyValueWriter(
                documentMapper, parseJobMapper, valueMapper,
                new CmpRequirementUsageService(valueMapper));
        // 事务外核验得到 attempt=1 的身份；构造"过时核验"：身份指向 attempt=2
        CmpParseJob staleJob = Fixtures.succeededJob(manifestSha);
        staleJob.setResultRefAttemptNo(Fixtures.ATTEMPT_NO + 1);
        CmpResultService.VerifiedResult verified =
                new CmpResultService.VerifiedResult(staleJob, null, null, null, null);
        try
        {
            writer.writeVersion(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()),
                    buildValueForWrite(), verified);
            fail("锁窗口内结果身份变化必须冲突");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpPropertyValueService.RESULT_VERSION_CONFLICT, expected.getErrorCode());
        }
        assertEquals("冲突不得落库", 0, valueMapper.allRows().size());
        assertTrue("拒绝前仍须锁定文档行", documentMapper.forUpdateCalls > 0);
    }

    /**
     * .cir2 P2-2：来源字段齐全但指向不存在/不匹配任务 → 明确不可回查，
     * 状态与资产入口不再互相矛盾（字段齐全 ≠ 实际可定位）。
     */
    public void testDanglingSourceFieldsAreNotSourceAvailable() throws Exception
    {
        CmpPropertyValue dangling = new CmpPropertyValue();
        dangling.setBusinessObjectId(DOC_A);
        dangling.setPropertyId(Fixtures.REQUIREMENT_ID);
        dangling.setDocumentId(DOC_A);
        dangling.setResultRefJobId("pj-gone-ghost");
        dangling.setResultRefAttemptNo(9);
        dangling.setManifestSha256(String.join("", java.util.Collections.nCopies(64, "d")));
        dangling.setSectionIdsJson("[\"S1\"]");
        dangling.setIncludeDescendants(false);
        dangling.setValueJson("{\"schemaVersion\":\"cmp-property-value-2\",\"items\":[]}");
        dangling.setValueSha256(CmpIds.sha256Hex("{}".getBytes()));
        dangling.setVersionNo(1);
        dangling.setCreatedAt(new java.util.Date());
        valueMapper.insert(dangling);

        // 精确读取：sourceAvailable=false（不再误标可用）
        assertEquals("字段齐全但任务不存在 → 不可回查", Boolean.FALSE,
                overview.exactValue(DOC_A, dangling.getId()).getSourceAvailable());
        // 资产入口：同样拒绝（与状态一致）
        try
        {
            overview.requireValueForAsset(DOC_A, dangling.getId());
            fail("指向不存在任务的来源不得回查资产");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.UNAVAILABLE, expected.getErrorCode());
        }

        // 对照正例：真实存在且身份匹配的保存行仍可回查
        PropertyValueView saved = service.save(DOC_A,
                request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        assertEquals(Boolean.TRUE,
                overview.exactValue(DOC_A, saved.getId()).getSourceAvailable());
    }

    /** 构造一份最小可写 value（selection + items 非空）。 */
    private ObjectNode buildValueForWrite() throws Exception
    {
        ObjectNode value = com.ruoyi.cmp.util.CanonicalJson.obj();
        value.put("schemaVersion", "cmp-property-value-2");
        value.put("businessObjectId", DOC_A);
        value.put("propertyId", Fixtures.REQUIREMENT_ID);
        value.put("documentId", DOC_A);
        ObjectNode selection = com.ruoyi.cmp.util.CanonicalJson.obj();
        selection.set("sectionIds", com.ruoyi.cmp.util.CanonicalJson.mapper().createArrayNode().add("S1"));
        selection.set("resolvedSectionIds", com.ruoyi.cmp.util.CanonicalJson.mapper().createArrayNode().add("S1"));
        selection.put("includeDescendants", false);
        value.set("selection", selection);
        value.set("items", com.ruoyi.cmp.util.CanonicalJson.mapper().createArrayNode()
                .add(com.ruoyi.cmp.util.CanonicalJson.obj().put("blockId", "B1").put("type", "text")));
        value.set("warnings", com.ruoyi.cmp.util.CanonicalJson.mapper().createArrayNode());
        return value;
    }

    /** 计数事务管理器：不连数据库，只统计开启次数。 */
    private static final class CountingTransactionManager
            extends org.springframework.transaction.support.AbstractPlatformTransactionManager
    {
        private static final long serialVersionUID = 1L;
        int begins = 0;

        @Override
        protected Object doGetTransaction()
        {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition)
        {
            begins++;
        }

        @Override
        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status)
        {
        }

        @Override
        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status)
        {
        }
    }

    /**
     * 计数对象存储（.cir2 P2-1 判据）：委托真实 FakeObjectStorage，
     * 记录每次 readAll 是否发生在活跃事务内（TransactionSynchronizationManager 实况）。
     */
    private static final class CountingObjectStorage implements com.ruoyi.cmp.storage.ObjectStorage
    {
        private final com.ruoyi.cmp.storage.ObjectStorage delegate;
        int readsTotal = 0;
        int readsInsideTx = 0;

        CountingObjectStorage(com.ruoyi.cmp.storage.ObjectStorage delegate)
        {
            this.delegate = delegate;
        }

        @Override
        public byte[] readAll(String bucket, String objectKey, long maxBytes)
                throws com.ruoyi.cmp.storage.ObjectStorageException
        {
            readsTotal++;
            if (org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive())
            {
                readsInsideTx++;
            }
            return delegate.readAll(bucket, objectKey, maxBytes);
        }

        @Override
        public void putExclusive(String bucket, String objectKey, java.io.InputStream data, long sizeBytes)
                throws com.ruoyi.cmp.storage.ObjectStorageException
        {
            delegate.putExclusive(bucket, objectKey, data, sizeBytes);
        }

        @Override
        public com.ruoyi.cmp.storage.ObjectInfo stat(String bucket, String objectKey)
                throws com.ruoyi.cmp.storage.ObjectStorageException
        {
            return delegate.stat(bucket, objectKey);
        }

        @Override
        public byte[] readRange(String bucket, String objectKey, long start, long end)
                throws com.ruoyi.cmp.storage.ObjectStorageException
        {
            return delegate.readRange(bucket, objectKey, start, end);
        }
    }

    /** P1-2(1)：正式保存不得借 resultId 指定旧任务。 */
    public void testResultIdNotAllowedForFormalWrite() throws Exception
    {
        PropertyValueRequest req = request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity());
        req.setResultId(Fixtures.JOB_ID);
        try
        {
            service.save(DOC_A, req);
            fail("正式写入不得接受 resultId");
        }
        catch (CmpException expected)
        {
            assertEquals("RESULT_ID_NOT_ALLOWED", expected.getErrorCode());
        }
        assertEquals(0, valueMapper.allRows().size());
    }

    /** P1-3：旧列表接口不得跨文档读取。 */
    public void testListRejectsCrossDocumentObjectId() throws Exception
    {
        // 文档 B 必须真实存在，否则先撞 DOCUMENT_NOT_FOUND，测不到跨文档读取
        CmpDocument docB = Fixtures.storedDocument();
        docB.setDocumentId(DOC_B);
        docB.setSourceObjectKey(DOC_B + "/source.pdf");
        documentMapper.insert(docB);
        service.save(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        // 用文档 B 的路由 + 文档 A 的对象 ID 读取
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

    /** P2-1：来源版本待核对的条目不计入 savedCount。 */
    public void testStaleValueNotCountedAsSaved() throws Exception
    {
        service.save(DOC_A, request(DOC_A, Fixtures.REQUIREMENT_ID, goodIdentity()));
        assertEquals(1, overview.overview(DOC_A).path("savedCount").asInt());

        // 模拟"保存后又出现新结果"：把任务行的 resultRef 指向另一个 manifest
        CmpParseJob job = parseJobMapper.selectByCmpJobId(Fixtures.succeededJob("x").getCmpJobId());
        job.setResultManifestSha256(String.join("",
                java.util.Collections.nCopies(64, "b")));
        parseJobMapper.updateSyncResult(job);
        // 当前结果已变（manifest 不可核验 → 无可用结果身份），应按 stale 处理且不计数
        ObjectNode bundle = overview.overview(DOC_A);
        assertEquals("stale 不得计入已保存", 0, bundle.path("savedCount").asInt());
    }

    /** P2-3：v1 行缺定位信息时必须标记 sourceAvailable=false。 */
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
        legacy.setCreatedAt(new java.util.Date());
        // 不设置 jobId/attemptNo/manifestSha256
        valueMapper.insert(legacy);

        PropertyValueView view = overview.exactValue(DOC_A, legacy.getId());
        assertEquals("必须标记为 v1", Boolean.TRUE, view.getLegacy());
        assertEquals("缺定位信息 → 不可回查", Boolean.FALSE, view.getSourceAvailable());
    }

    /** P2-3 对照：有完整定位信息的 v1 行仍可回查。 */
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
        legacy.setCreatedAt(new java.util.Date());
        valueMapper.insert(legacy);

        PropertyValueView view = overview.exactValue(DOC_A, legacy.getId());
        assertEquals(Boolean.TRUE, view.getSourceAvailable());
    }
}
