package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper;
import com.ruoyi.cmp.service.CmpAssetReadContext;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpRequirementCatalog;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.storage.ObjectInfo;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorageException;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * TASK-CMP-READ-PERFORMANCE-04 §6.1 / RP13：**弱证据不得提升到强边界**。
 *
 * 场景固定为「目标资产正确、无关资产损坏」，逐入口验证：
 * <ul>
 *   <li>目标资产读取（{@link CmpAssetReadContext}）——**成功**（这是它的边界）；</li>
 *   <li>full 完整核验 → 拒绝；</li>
 *   <li>**概览**（overview）→ 不得给出结果身份 / 不得宣称可用；</li>
 *   <li>**保存**（save）→ 必须拒绝。</li>
 * </ul>
 * 这些是**行为**证据，不依赖反射断言。
 */
public class CmpWeakEvidenceBoundaryTest extends TestCase
{
    private static final String DOC = "cmp-mvp-weakboundary00000000000001";
    private static final String JOB = "pj-weakboundary0000000000000000001";
    private static final String VERSION = "parser-0.4.0";
    private static final byte[] TARGET = new byte[] {1, 1, 1, 1};
    private static final byte[] OTHER = new byte[] {2, 2, 2, 2, 2};

    static class Mem implements ObjectStorage
    {
        final java.util.Map<String, byte[]> m = new java.util.LinkedHashMap<>();

        void seed(String b, String k, byte[] v)
        {
            m.put(b + "/" + k, v);
        }

        @Override
        public void putExclusive(String b, String k, InputStream d, long s)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] readAll(String b, String k, long max) throws ObjectStorageException
        {
            byte[] v = m.get(b + "/" + k);
            if (v == null)
            {
                throw new ObjectStorageException("missing: " + k);
            }
            return v;
        }

        @Override
        public ObjectInfo stat(String b, String k) throws ObjectStorageException
        {
            return new ObjectInfo(readAll(b, k, 1 << 20).length);
        }

        @Override
        public byte[] readRange(String b, String k, long s, long e) throws ObjectStorageException
        {
            return readAll(b, k, 1 << 20);
        }
    }

    private Mem storage;
    private CmpParseJob job;
    private CmpResultService resultService;
    private CmpAssetReadContext readContext;
    private CmpRequirementOverviewService overviewService;
    private CmpPropertyValueService propertyValueService;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeCmpDocumentMapper documentMapper;

    private static String keyOf(String name)
    {
        return DOC + "/" + VERSION + "/jobs/" + JOB + "/a1/assets/" + name;
    }

    private static String repeat(String u, int n)
    {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++)
        {
            sb.append(u);
        }
        return sb.toString();
    }

    @Override
    protected void setUp() throws Exception
    {
        CmpProperties props = new CmpProperties();
        storage = new Mem();
        parseJobMapper = new FakeCmpParseJobMapper();
        documentMapper = new FakeCmpDocumentMapper();

        ObjectNode structure = CanonicalJson.obj();
        structure.put("schemaVersion", "1.0");
        structure.put("documentId", DOC);
        structure.put("parserVersion", VERSION);
        structure.put("pageCount", 1);
        ObjectNode src = CanonicalJson.obj();
        src.put("bucket", "cmp-source");
        src.put("objectKey", DOC + "/source.pdf");
        src.put("sha256", repeat("ab", 32));
        structure.set("source", src);
        ArrayNode sAssets = structure.putArray("assets");
        for (String n : new String[] {"IM_T", "IM_OTHER"})
        {
            ObjectNode a = CanonicalJson.obj();
            a.put("assetId", n);
            a.put("objectKey", keyOf(n + ".png"));
            sAssets.add(a);
        }
        ArrayNode sections = structure.putArray("sections");
        ObjectNode s1 = CanonicalJson.obj();
        s1.put("sectionId", "S1");
        s1.put("title", "概述");
        s1.put("number", "1");
        ArrayNode direct = s1.putArray("directBlockIds");
        direct.add("B1");
        sections.add(s1);
        ArrayNode blocks = structure.putArray("blocks");
        structure.putArray("warnings");
        ObjectNode b1 = CanonicalJson.obj();
        b1.put("blockId", "B1");
        b1.put("type", "image");
        b1.put("sectionId", "S1");
        b1.put("assetId", "IM_T");
        b1.put("page", 1);
        b1.put("order", 1);
        blocks.add(b1);
        byte[] structureBytes = CanonicalJson.canonical(structure).getBytes(StandardCharsets.UTF_8);
        String structureKey = DOC + "/" + VERSION + "/jobs/" + JOB + "/a1/structure.json";
        storage.seed("cmp-structured", structureKey, structureBytes);

        ObjectNode manifest = CanonicalJson.obj();
        manifest.put("jobId", JOB);
        manifest.put("attemptNo", 1);
        manifest.put("documentId", DOC);
        manifest.put("parserVersion", VERSION);
        ObjectNode mi = CanonicalJson.obj();
        mi.put("bucket", "cmp-source");
        mi.put("objectKey", DOC + "/source.pdf");
        mi.put("sha256", repeat("ab", 32));
        manifest.set("input", mi);
        ObjectNode sr = CanonicalJson.obj();
        sr.put("bucket", "cmp-structured");
        sr.put("objectKey", structureKey);
        sr.put("sha256", CmpIds.sha256Hex(structureBytes));
        manifest.set("structure", sr);
        ArrayNode assets = manifest.putArray("assets");
        assets.add(asset("IM_T", TARGET));
        assets.add(asset("IM_OTHER", OTHER));
        byte[] manifestBytes = CanonicalJson.canonical(manifest).getBytes(StandardCharsets.UTF_8);
        String manifestKey = DOC + "/" + VERSION + "/jobs/" + JOB + "/a1/manifest.json";
        storage.seed("cmp-structured", manifestKey, manifestBytes);

        storage.seed("cmp-assets", keyOf("IM_T.png"), TARGET);
        storage.seed("cmp-assets", keyOf("IM_OTHER.png"), OTHER);

        job = new CmpParseJob();
        job.setCmpJobId("cmpj-weakboundary000000000001");
        job.setDocumentId(DOC);
        job.setIdempotencyKey("idem-weakboundary-1");
        job.setSyncState("SYNCED");
        job.setNativeState("SUCCEEDED");
        job.setPythonJobId(JOB);
        job.setResultRefJobId(JOB);
        job.setResultRefAttemptNo(1);
        job.setResultManifestKey(manifestKey);
        job.setResultManifestSha256(CmpIds.sha256Hex(manifestBytes));
        job.setCreatedAt(new java.util.Date());
        job.setUpdatedAt(new java.util.Date());
        parseJobMapper.insert(job);

        com.ruoyi.cmp.domain.CmpDocument doc = com.ruoyi.cmp.fakes.Fixtures.storedDocument();
        doc.setDocumentId(DOC);
        documentMapper.insert(doc);

        resultService = new CmpResultService(parseJobMapper, storage, props);
        readContext = new CmpAssetReadContext(parseJobMapper, storage, props, resultService);
        overviewService = new CmpRequirementOverviewService(documentMapper, parseJobMapper,
                new FakeCmpPropertyValueMapper(), new CmpRequirementCatalog(), resultService);
        propertyValueService = new CmpPropertyValueService(documentMapper, parseJobMapper,
                new FakeCmpPropertyValueMapper(), resultService);
    }

    private static ObjectNode asset(String id, byte[] bytes)
    {
        ObjectNode n = CanonicalJson.obj();
        n.put("assetId", id);
        n.put("type", "embedded_image");
        n.put("page", 1);
        n.put("objectKey", keyOf(id + ".png"));
        n.put("sizeBytes", bytes.length);
        n.put("sha256", CmpIds.sha256Hex(bytes));
        n.put("extractionStatus", "SUCCESS");
        return n;
    }

    /** 把"无关资产"按同大小篡改（字节不同，长度一致）。 */
    private void breakUnrelatedAsset()
    {
        byte[] broken = new byte[OTHER.length];
        for (int i = 0; i < broken.length; i++)
        {
            broken[i] = 9;
        }
        storage.seed("cmp-assets", keyOf("IM_OTHER.png"), broken);
    }

    // ---------------------------------------------------------------- 前提：目标确实可读

    public void testTargetAssetStillReadableInThisScenario() throws Exception
    {
        breakUnrelatedAsset();
        CmpAssetReadContext.TargetAsset t = readContext.read(job, "IM_T");
        assertEquals("目标资产本身可读（目标证据的边界）", TARGET.length, t.getBytes().length);
    }

    // ---------------------------------------------------------------- full

    public void testFullVerificationRejects() throws Exception
    {
        breakUnrelatedAsset();
        assertFalse(resultService.isResultAvailable(job));
        try
        {
            resultService.requireVerified(job);
            fail("无关资产损坏时 full 必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(CmpResultService.INTEGRITY, e.getErrorCode());
        }
    }

    // ---------------------------------------------------------------- 概览

    public void testOverviewDoesNotExposeResultIdentityWhenUnrelatedAssetBroken() throws Exception
    {
        breakUnrelatedAsset();
        ObjectNode overview = overviewService.overview(DOC);
        assertNotNull(overview);
        // 概览在核验不通过时不得给出当前结果身份（否则前端会把它当作"可用结果"）
        assertTrue("无关资产损坏时概览不得返回结果身份",
                overview.path("resultIdentity").isNull() || overview.path("resultIdentity").isMissingNode());
    }

    // ---------------------------------------------------------------- 保存

    public void testSaveRejectsWhenUnrelatedAssetBroken() throws Exception
    {
        breakUnrelatedAsset();
        PropertyValueRequest req = new PropertyValueRequest();
        req.setBusinessObjectId(DOC);
        req.setPropertyId("CMP-REQ-0001");
        req.setSectionIds(Collections.singletonList("S1"));
        ResultIdentity id = new ResultIdentity();
        id.setJobId(JOB);
        id.setAttemptNo(1);
        id.setManifestSha256(job.getResultManifestSha256());
        req.setResultIdentity(id);
        // V1.1：旧逐条入口先按目标校验拒绝写入（小类不是写入目标）
        try
        {
            propertyValueService.save(DOC, req);
            fail("旧逐条入口不得写入");
        }
        catch (CmpException e)
        {
            assertEquals(CmpRequirementCatalog.FILL_TARGET_NOT_GROUP, e.getErrorCode());
        }
        // 弱证据门禁仍在权威核验入口生效（工作台写入共用此门禁）
        try
        {
            resultService.requireVerified(DOC);
            fail("无关资产损坏时核验必须失败");
        }
        catch (CmpException e)
        {
            assertEquals("核验拒绝原因必须是完整性错误",
                    CmpResultService.INTEGRITY, e.getErrorCode());
        }
    }

    /** 对照：资产都完好时保存不应因完整性被拒（排除"因为别的原因失败"）。 */
    public void testSaveNotRejectedForIntegrityWhenAllAssetsIntact() throws Exception
    {
        assertTrue("前提：全部资产完好时结果可用", resultService.isResultAvailable(job));
        PropertyValueRequest req = new PropertyValueRequest();
        req.setBusinessObjectId(DOC);
        req.setPropertyId("CMP-REQ-0001");
        req.setSectionIds(Collections.singletonList("S1"));
        ResultIdentity id = new ResultIdentity();
        id.setJobId(JOB);
        id.setAttemptNo(1);
        id.setManifestSha256(job.getResultManifestSha256());
        req.setResultIdentity(id);
        try
        {
            propertyValueService.save(DOC, req);
        }
        catch (CmpException e)
        {
            assertFalse("完好资产时不得因完整性被拒，实际=" + e.getErrorCode() + " " + e.getMessage(),
                    CmpResultService.INTEGRITY.equals(e.getErrorCode()));
        }
    }
}
