package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.service.CmpAssetReadContext;
import com.ruoyi.cmp.service.CmpAssetService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.storage.ObjectInfo;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorageException;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TASK-CMP-READ-PERFORMANCE-04 §6.1：**目标资产读取证据**（RP11 / RP12 / RP13）。
 *
 * 用双资产夹具记录每一次 bucket/key 读取，证明：
 * <ul>
 *   <li>单次目标资产响应：manifest 1 次、structure 1 次、目标资产 1 次，<b>其他资产 0 次</b>；</li>
 *   <li>目标字节本次实算 SHA（同大小篡改必拒）；</li>
 *   <li>「目标图正确、无关图损坏」：目标读取成功，但 full / 结构 / 概览仍按原契约拒绝——
 *       弱证据不得提升为全局可用。</li>
 * </ul>
 */
public class CmpAssetReadScopeTest extends TestCase
{
    private static final String DOC = "cmp-mvp-readscope000000000000000001";
    private static final String JOB = "pj-readscope0000000000000000000001";
    private static final int ATTEMPT = 1;
    private static final String VERSION = "parser-0.4.0";
    private static final byte[] TARGET = new byte[] {7, 7, 7, 7, 7};
    private static final byte[] OTHER = new byte[] {8, 8, 8, 8, 8, 8};
    private static final String SOURCE_SHA = repeat("ab", 32);

    /** 记录每次 readAll/stat 的 bucket/key。 */
    static class RecordingStorage implements ObjectStorage
    {
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        final List<String> reads = new ArrayList<>();
        final List<String> stats = new ArrayList<>();

        void seed(String bucket, String key, byte[] bytes)
        {
            objects.put(bucket + "/" + key, bytes);
        }

        @Override
        public void putExclusive(String bucket, String objectKey, InputStream data, long sizeBytes)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] readAll(String bucket, String objectKey, long maxBytes)
                throws ObjectStorageException
        {
            reads.add(bucket + "/" + objectKey);
            byte[] b = objects.get(bucket + "/" + objectKey);
            if (b == null)
            {
                throw new ObjectStorageException("missing");
            }
            return b;
        }

        @Override
        public ObjectInfo stat(String bucket, String objectKey) throws ObjectStorageException
        {
            stats.add(bucket + "/" + objectKey);
            byte[] b = objects.get(bucket + "/" + objectKey);
            if (b == null)
            {
                throw new ObjectStorageException("missing");
            }
            return new ObjectInfo(b.length);
        }

        @Override
        public byte[] readRange(String bucket, String objectKey, long start, long end)
                throws ObjectStorageException
        {
            reads.add(bucket + "/" + objectKey);
            return objects.get(bucket + "/" + objectKey);
        }

        int count(String keyFragment)
        {
            int n = 0;
            for (String r : reads)
            {
                if (r.contains(keyFragment))
                {
                    n++;
                }
            }
            return n;
        }
    }

    private static String repeat(String unit, int n)
    {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++)
        {
            sb.append(unit);
        }
        return sb.toString();
    }

    private RecordingStorage storage;
    private FakeCmpParseJobMapper parseJobMapper;
    private CmpProperties props;
    private CmpAssetReadContext context;
    private CmpAssetService assetService;
    private CmpResultService resultService;
    private CmpParseJob job;

    private static String assetKey(String name)
    {
        return DOC + "/" + VERSION + "/jobs/" + JOB + "/a" + ATTEMPT + "/assets/" + name;
    }

    @Override
    protected void setUp() throws Exception
    {
        props = new CmpProperties();
        storage = new RecordingStorage();
        parseJobMapper = new FakeCmpParseJobMapper();

        // ---- 构造含**两个**资产的结果（目标 IM_T + 无关 IM_OTHER）
        String targetKey = assetKey("IM_T.png");
        String otherKey = assetKey("IM_OTHER.png");
        storage.seed("cmp-assets", targetKey, TARGET);
        storage.seed("cmp-assets", otherKey, OTHER);

        ObjectNode structure = CanonicalJson.obj();
        structure.put("schemaVersion", "1.0");
        structure.put("documentId", DOC);
        structure.put("parserVersion", VERSION);
        structure.put("pageCount", 1);
        ObjectNode src = CanonicalJson.obj();
        src.put("bucket", "cmp-source");
        src.put("objectKey", DOC + "/source.pdf");
        src.put("sha256", SOURCE_SHA);
        structure.set("source", src);
        ArrayNode sAssets = structure.putArray("assets");
        for (String[] a : new String[][] {{"IM_T", targetKey}, {"IM_OTHER", otherKey}})
        {
            ObjectNode n = CanonicalJson.obj();
            n.put("assetId", a[0]);
            n.put("objectKey", a[1]);
            sAssets.add(n);
        }
        structure.putArray("sections");
        structure.putArray("warnings");
        structure.putArray("blocks");
        byte[] structureBytes = CanonicalJson.canonical(structure).getBytes(StandardCharsets.UTF_8);
        String structureKey = DOC + "/" + VERSION + "/jobs/" + JOB + "/a" + ATTEMPT + "/structure.json";
        storage.seed("cmp-structured", structureKey, structureBytes);

        ObjectNode manifest = CanonicalJson.obj();
        manifest.put("jobId", JOB);
        manifest.put("attemptNo", ATTEMPT);
        manifest.put("documentId", DOC);
        manifest.put("parserVersion", VERSION);
        ObjectNode mInput = CanonicalJson.obj();
        mInput.put("bucket", "cmp-source");
        mInput.put("objectKey", DOC + "/source.pdf");
        mInput.put("sha256", SOURCE_SHA);
        manifest.set("input", mInput);
        ObjectNode sRef = CanonicalJson.obj();
        sRef.put("bucket", "cmp-structured");
        sRef.put("objectKey", structureKey);
        sRef.put("sha256", CmpIds.sha256Hex(structureBytes));
        manifest.set("structure", sRef);
        ArrayNode assets = manifest.putArray("assets");
        assets.add(asset("IM_T", "embedded_image", targetKey, TARGET));
        assets.add(asset("IM_OTHER", "embedded_image", otherKey, OTHER));
        byte[] manifestBytes = CanonicalJson.canonical(manifest).getBytes(StandardCharsets.UTF_8);
        String manifestKey = DOC + "/" + VERSION + "/jobs/" + JOB + "/a" + ATTEMPT + "/manifest.json";
        storage.seed("cmp-structured", manifestKey, manifestBytes);

        job = new CmpParseJob();
        job.setCmpJobId("cmpj-readscope0000000000000001");
        job.setDocumentId(DOC);
        job.setIdempotencyKey("idem-readscope-01");
        job.setSyncState("SYNCED");
        job.setNativeState("SUCCEEDED");
        job.setPythonJobId(JOB);
        job.setResultRefJobId(JOB);
        job.setResultRefAttemptNo(ATTEMPT);
        job.setResultManifestKey(manifestKey);
        job.setResultManifestSha256(CmpIds.sha256Hex(manifestBytes));
        job.setCreatedAt(new java.util.Date());
        job.setUpdatedAt(new java.util.Date());
        parseJobMapper.insert(job);

        resultService = new CmpResultService(parseJobMapper, storage, props);
        context = new CmpAssetReadContext(parseJobMapper, storage, props, resultService);
        assetService = new CmpAssetService(new FakeCmpDocumentMapper(), resultService, storage, props);
        // parseJobMapper 由 setter 注入（生产由 Spring 注入），测试须显式挂上
        assetService.setHistoryDependencies(null, parseJobMapper);
    }

    private static ObjectNode asset(String id, String type, String key, byte[] bytes)
    {
        ObjectNode n = CanonicalJson.obj();
        n.put("assetId", id);
        n.put("type", type);
        n.put("page", 1);
        n.put("objectKey", key);
        n.put("sizeBytes", bytes.length);
        n.put("sha256", CmpIds.sha256Hex(bytes));
        n.put("extractionStatus", "SUCCESS");
        return n;
    }

    // ------------------------------------------------------------ RP11 读取次数

    public void testTargetReadTouchesOnlyManifestStructureAndTarget() throws Exception
    {
        storage.reads.clear();
        CmpAssetReadContext.TargetAsset t = context.read(job, "IM_T");
        assertEquals(TARGET.length, t.getBytes().length);
        assertEquals("manifest 至多读取一次", 1, storage.count("/manifest.json"));
        assertEquals("structure 至多读取一次", 1, storage.count("/structure.json"));
        assertEquals("目标资产读取一次", 1, storage.count("IM_T.png"));
        assertEquals("**其他资产字节读取必须为 0**", 0, storage.count("IM_OTHER.png"));
        assertEquals("单次响应总读取次数 = 3", 3, storage.reads.size());
        assertEquals("image/png", t.getContentType());
    }

    public void testContentTypeComesFromSameContextNoExtraReads() throws Exception
    {
        storage.reads.clear();
        String ct = assetService.assetContentType(DOC, "IM_T");
        assertEquals("image/png", ct);
        assertEquals("查 Content-Type 不得追加其他资产读取", 0, storage.count("IM_OTHER.png"));
        assertTrue("Content-Type 查询读取次数有限", storage.reads.size() <= 3);
    }

    // ------------------------------------------------------------ RP12 目标校验

    public void testSameSizeTamperRejected() throws Exception
    {
        // 同大小、不同字节
        storage.seed("cmp-assets", assetKey("IM_T.png"), new byte[] {9, 7, 7, 7, 7});
        try
        {
            context.read(job, "IM_T");
            fail("同大小篡改必须被 SHA 拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(CmpResultService.INTEGRITY, e.getErrorCode());
            assertTrue(e.getMessage().contains("哈希"));
        }
    }

    public void testMissingTargetRejected() throws Exception
    {
        storage.objects.remove("cmp-assets/" + assetKey("IM_T.png"));
        try
        {
            context.read(job, "IM_T");
            fail("目标资产缺失必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(CmpResultService.INTEGRITY, e.getErrorCode());
        }
    }

    public void testManifestShaMismatchRejected() throws Exception
    {
        job.setResultManifestSha256(new String(new char[64]).replace(' ', 'c'));
        try
        {
            context.read(job, "IM_T");
            fail("manifest SHA 不符必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(CmpResultService.INTEGRITY, e.getErrorCode());
        }
    }

    public void testUnknownAssetNotFound() throws Exception
    {
        try
        {
            context.read(job, "IM_NOPE");
            fail("未知 assetId 必须拒绝");
        }
        catch (CmpException e)
        {
            // R1-1 后：元数据/集合校验在定位之前抛 INTEGRITY 也属合法拒绝路径
            assertTrue("应返回 404 或 409（完整性）",
                    e.getHttpStatus() == 404 || e.getHttpStatus() == 409);
        }
    }

    // ------------------------------------------------------------ RP13 弱证据不得升级

    /**
     * 核心对照：**无关资产损坏**时
     * —— 目标资产读取仍然成功（这是目标证据的边界），
     * —— 但 full 完整核验必须按原契约拒绝。
     */
    public void testTargetReadableWhileUnrelatedAssetBrokenButFullRejects() throws Exception
    {
        // 同大小篡改"无关资产"
        storage.seed("cmp-assets", assetKey("IM_OTHER.png"), new byte[] {9, 9, 9, 9, 9, 9});

        // 目标资产可读（只证明"这一个"可读）
        CmpAssetReadContext.TargetAsset t = context.read(job, "IM_T");
        assertEquals(TARGET.length, t.getBytes().length);

        // 但全局可用性仍按原契约拒绝（弱证据不得提升）
        assertFalse("无关资产损坏时 isResultAvailable 必须为 false",
                resultService.isResultAvailable(job));
        try
        {
            resultService.requireVerified(job);
            fail("full 完整核验必须拒绝");
        }
        catch (CmpException e)
        {
            assertEquals(CmpResultService.INTEGRITY, e.getErrorCode());
        }
    }

    /** 目标资产路径**不会**返回 VerifiedResult：类型层面即无法用于保存/概览/full。 */
    public void testTargetContextDoesNotExposeVerifiedResult()
    {
        for (java.lang.reflect.Method m : CmpAssetReadContext.class.getDeclaredMethods())
        {
            if (!m.getReturnType().getSimpleName().contains("VerifiedResult"))
            {
                continue;
            }
            fail("目标资产读取上下文不得返回 VerifiedResult: " + m.getName());
        }
        // 也确认它不暴露任何"可用性"判断入口
        for (java.lang.reflect.Method m : CmpAssetReadContext.class.getDeclaredMethods())
        {
            assertFalse("目标上下文不得提供可用性判断: " + m.getName(),
                    m.getName().toLowerCase().contains("availab"));
        }
    }
}
