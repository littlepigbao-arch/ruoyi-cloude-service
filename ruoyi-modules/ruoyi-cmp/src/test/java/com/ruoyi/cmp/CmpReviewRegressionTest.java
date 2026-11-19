package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.dto.ParseJobCreateRequest;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.FakePythonClient;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.python.PythonJobView;
import com.ruoyi.cmp.service.CmpAssetService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpQueryService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

/**
 * 复核 R1–R3 的**反例回归**（独立复核 .cmr1 提出）：
 * 每条都构造"修复前会通过、修复后必须被拒绝/纠正"的场景，验证持久化结果而非仅方法调用。
 */
public class CmpReviewRegressionTest extends TestCase
{
    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeObjectStorage storage;
    private CmpProperties props;

    @Override
    protected void setUp()
    {
        documentMapper = new FakeCmpDocumentMapper();
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new FakeObjectStorage();
        props = new CmpProperties();
        // 桶名必须与 Fixtures.manifest() 中声明的 bucket 一致（cmp-structured / cmp-assets），
        // 否则读的是另一个桶，核验必然"结果对象读取失败"。
        props.getBuckets().setSource("cmp-source");
        props.getBuckets().setStructure("cmp-structured");
        props.getBuckets().setAssets("cmp-assets");
        documentMapper.insert(Fixtures.storedDocument());
    }

    private CmpParseJobService serviceWith(FakePythonClient client)
    {
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, props);
        return new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, props);
    }

    private static ParseJobCreateRequest request(String key)
    {
        ParseJobCreateRequest request = new ParseJobCreateRequest();
        request.setIdempotencyKey(key);
        return request;
    }

    private static CmpPythonException transportFailure()
    {
        return new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "连接失败", null);
    }

    // ------------------------------------------------------------------ R1

    /**
     * R1：首个创建请求已提交但响应丢失（传输失败）→ UNKNOWN 且 pythonJobId 为空。
     * 同键重放必须向 Python 同键同体核对，成功则补回 jobId 并转 SYNCED；
     * 修复前该分支直接返回本地 UNKNOWN 记录，身份永久丢失。
     */
    public void testR1ReplayRecoversLostPythonJobId() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenThrow(transportFailure())                                   // 首次：响应丢失
                .thenReturn(FakePythonClient.view("pj-recovered000000000000000000001", "QUEUED",
                        Fixtures.DOCUMENT_ID));                                   // 重放：服务端已创建
        CmpParseJobService service = serviceWith(client);

        ParseJobView first = service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000001"));
        assertEquals("首次响应丢失应为 UNKNOWN", "UNKNOWN", first.getSyncState());
        assertNull("首次未拿到 pythonJobId", first.getPythonJobId());

        ParseJobView replay = service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000001"));
        assertEquals("重放须补回 pythonJobId",
                "pj-recovered000000000000000000001", replay.getPythonJobId());
        assertEquals("核对成功后转 SYNCED", "SYNCED", replay.getSyncState());
        assertEquals("仍只有一条 CMP 记录", 1, parseJobMapper.count());

        // 持久化核验：不是只在返回对象上改
        assertEquals("pj-recovered000000000000000000001",
                parseJobMapper.selectByCmpJobId(replay.getCmpJobId()).getPythonJobId());
    }

    /**
     * R1 反例：核对本身也失败时，不得伪造成功，仍为 UNKNOWN 且无 jobId。
     */
    public void testR1ReplayFailureStaysUnknown() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenThrow(transportFailure())
                .thenThrow(transportFailure());
        CmpParseJobService service = serviceWith(client);

        service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000002"));
        ParseJobView replay = service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000002"));
        assertEquals("UNKNOWN", replay.getSyncState());
        assertNull("核对失败不得伪造 jobId", replay.getPythonJobId());
    }

    /** R1：已拿到 jobId 的记录重放**不应**再次调用创建（避免无谓重放）。 */
    public void testR1ReplayWithJobIdDoesNotCallCreateAgain() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-already00000000000000000000001", "QUEUED",
                        Fixtures.DOCUMENT_ID));
        CmpParseJobService service = serviceWith(client);
        service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000003"));
        ParseJobView replay = service.create(Fixtures.DOCUMENT_ID, request("idem-r1-key-000003"));
        // 脚本只装了一条；若再次调用会抛 "脚本已耗尽"
        assertEquals("pj-already00000000000000000000001", replay.getPythonJobId());
        assertEquals("SYNCED", replay.getSyncState());
    }

    // ------------------------------------------------------------------ R2

    /**
     * R2：一次成功同步后，后续查询遇传输失败，必须把 sync_state 落为 UNKNOWN。
     * 修复前 SQL 带 `sync_state != 'SYNCED'`，更新零行，页面继续显示旧 RUNNING。
     */
    public void testR2QueryAfterSyncThenNetworkFailureBecomesUnknown() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-r2query0000000000000000000001", "RUNNING",
                        Fixtures.DOCUMENT_ID))                    // 创建成功
                .thenReturn(FakePythonClient.view("pj-r2query0000000000000000000001", "RUNNING",
                        Fixtures.DOCUMENT_ID))                    // 查询成功 → SYNCED
                .thenThrow(transportFailure());                   // 再查询断网
        CmpParseJobService service = serviceWith(client);
        CmpQueryService query = new CmpQueryService(parseJobMapper, client, service);

        ParseJobView created = service.create(Fixtures.DOCUMENT_ID, request("idem-r2-key-000001"));
        assertEquals("SYNCED", created.getSyncState());
        query.get(created.getCmpJobId());
        assertEquals("SYNCED", parseJobMapper.selectByCmpJobId(created.getCmpJobId()).getSyncState());

        ParseJobView afterFailure = query.get(created.getCmpJobId());
        assertEquals("断网后必须落 UNKNOWN", "UNKNOWN", afterFailure.getSyncState());
        assertEquals("持久化值也必须是 UNKNOWN", "UNKNOWN",
                parseJobMapper.selectByCmpJobId(created.getCmpJobId()).getSyncState());
        assertEquals("保留最后已知原生状态", "RUNNING", afterFailure.getNativeState());
    }

    /** R2：取消路径同样——成功同步后取消遇断网也须 UNKNOWN。 */
    public void testR2CancelAfterSyncThenNetworkFailureBecomesUnknown() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-r2cancel000000000000000000001", "RUNNING",
                        Fixtures.DOCUMENT_ID))
                .thenThrow(transportFailure());
        CmpParseJobService service = serviceWith(client);
        CmpQueryService query = new CmpQueryService(parseJobMapper, client, service);
        ParseJobView created = service.create(Fixtures.DOCUMENT_ID, request("idem-r2-key-000002"));
        try
        {
            query.cancel(created.getCmpJobId());
            fail("传输失败应当向上抛出");
        }
        catch (CmpException expected)
        {
            // 契约：传输层失败向调用方报 503
        }
        assertEquals("取消断网后持久化应为 UNKNOWN", "UNKNOWN",
                parseJobMapper.selectByCmpJobId(created.getCmpJobId()).getSyncState());
    }

    // ------------------------------------------------------------------ R3

    /** 默认 manifest 对象（structure 与资产声明均取自 Fixtures）。 */
    private static ObjectNode defaultManifest()
    {
        return Fixtures.manifest(Fixtures.structureBytes(),
                CmpIds.sha256Hex(Fixtures.structureBytes()));
    }

    /**
     * 构造一个"已正式发布"的任务记录（直接用 Fixtures.succeededJob，避免被 create 视图覆盖引用）。
     * manifest 默认绑定完整 structure 的哈希。
     */
    private CmpResultService verifiedJob() throws Exception
    {
        byte[] manifestBytes = Fixtures.manifestBytes(defaultManifest());
        parseJobMapper.insert(Fixtures.succeededJob(CmpIds.sha256Hex(manifestBytes)));
        return new CmpResultService(parseJobMapper, storage, props);
    }

    private static final byte[] ASSET_BYTES = new byte[] {1, 2, 3, 4};   // 与 Fixtures.manifest 声明一致

    private static String assetKey()
    {
        return Fixtures.DOCUMENT_ID + "/" + Fixtures.PARSER_VERSION + "/jobs/" + Fixtures.JOB_ID
                + "/a1/assets/IM1.png";
    }

    private void putPublishedObjects() throws Exception
    {
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, Fixtures.manifestBytes(defaultManifest()));
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        storage.seed("cmp-assets", assetKey(), ASSET_BYTES);
    }

    /** R3 对照：完整发布（资产存在且字节一致）必须判为可用。 */
    public void testR3CompletePublicationIsAvailable() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        putPublishedObjects();
        assertNotNull("完整发布应通过核验", resultService.requireVerified(Fixtures.DOCUMENT_ID));
    }

    /** R3：manifest 声明资产但对象不存在 → 资产接口必须拒绝，不能返回可用结果。 */
    public void testR3MissingAssetIsRejected() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, Fixtures.manifestBytes(defaultManifest()));
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        // 故意不写资产对象
        CmpAssetService assetService = new CmpAssetService(documentMapper, resultService, storage, props);
        assetService.setHistoryDependencies(null, parseJobMapper);
        try
        {
            assetService.asset(Fixtures.DOCUMENT_ID, "IM1");
            fail("缺失资产不得返回字节");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    /** R3：资产字节被替换（同长不同内容）→ 必须按哈希拒绝。 */
    public void testR3DriftedAssetBytesAreRejected() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, Fixtures.manifestBytes(defaultManifest()));
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        byte[] drifted = ASSET_BYTES.clone();
        drifted[0] = (byte) (drifted[0] ^ 0xFF);   // 同长度、不同字节
        storage.seed("cmp-assets", assetKey(), drifted);
        CmpAssetService assetService = new CmpAssetService(documentMapper, resultService, storage, props);
        assetService.setHistoryDependencies(null, parseJobMapper);
        try
        {
            assetService.asset(Fixtures.DOCUMENT_ID, "IM1");
            fail("漂移资产不得返回");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    /** R3：structure 只有 source、缺 sections/blocks → 必须判为不可用。 */
    public void testR3IncompleteStructureIsRejected() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        ObjectNode minimal = CanonicalJson.obj();
        minimal.put("schemaVersion", "1.0");
        minimal.put("documentId", Fixtures.DOCUMENT_ID);
        minimal.put("parserVersion", Fixtures.PARSER_VERSION);
        minimal.set("source", Fixtures.structure().path("source"));
        byte[] minimalBytes = CanonicalJson.canonical(minimal).getBytes(StandardCharsets.UTF_8);
        // 让 manifest 绑定这份残缺 structure 的哈希，排除"哈希不符"这条更早的拒绝路径
        ObjectNode manifest = Fixtures.manifest(minimalBytes, CmpIds.sha256Hex(minimalBytes));
        ObjectNode structureRef = (ObjectNode) manifest.path("structure");
        structureRef.put("objectKey", Fixtures.STRUCTURE_KEY);
        structureRef.put("sha256", CmpIds.sha256Hex(minimalBytes));
        structureRef.put("sizeBytes", minimalBytes.length);
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        com.ruoyi.cmp.domain.CmpParseJob job =
                parseJobMapper.selectByCmpJobId(resultServiceJobCmpId());
        job.setResultManifestSha256(CmpIds.sha256Hex(manifestBytes));
        parseJobMapper.updateSyncResult(job);
        assertEquals("前置：manifest 已绑定残缺 structure 哈希",
                CmpIds.sha256Hex(manifestBytes), job.getResultManifestSha256());
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, minimalBytes);

        try
        {
            resultService.requireVerified(Fixtures.DOCUMENT_ID);
            fail("残缺 structure 不得判为可用");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
    }

    // ------------------------------------------------------------------ R2-2（资产核验下沉到可用性/属性边界）

    /** R2-2：资产缺失时**结果可用性**必须失败（不只是下载接口）。 */
    public void testR2_2MissingAssetFailsAvailability() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory(
                java.nio.file.Paths.get("G:/temp"), "cmp-r22-");
        try
        {
            storage.seed("cmp-structured", Fixtures.MANIFEST_KEY,
                    Fixtures.manifestBytes(defaultManifest()));
            storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
            // 故意不写资产对象 → 可用性必须失败
            try
            {
                resultService.requireVerified(Fixtures.DOCUMENT_ID);
                fail("资产缺失不得判为可用");
            }
            catch (CmpException expected)
            {
                assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
            }
        }
        finally
        {
            java.nio.file.Files.deleteIfExists(tmp);
        }
    }

    /** R2-2：资产字节漂移时**属性预览与保存**都必须被拒绝。 */
    public void testR2_2DriftedAssetBlocksPropertyPreviewAndSave() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY,
                Fixtures.manifestBytes(defaultManifest()));
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        byte[] drifted = ASSET_BYTES.clone();
        drifted[0] = (byte) (drifted[0] ^ 0xFF);       // 同长度、不同字节
        storage.seed("cmp-assets", assetKey(), drifted);

        com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper valueMapper =
                new com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper();
        CmpPropertyValueService values = new CmpPropertyValueService(
                documentMapper, parseJobMapper, valueMapper, resultService);

        com.ruoyi.cmp.dto.PropertyValueRequest request = new com.ruoyi.cmp.dto.PropertyValueRequest();
        request.setPropertyId(com.ruoyi.cmp.fakes.Fixtures.REQUIREMENT_ID);
        request.setBusinessObjectId(com.ruoyi.cmp.fakes.Fixtures.DOCUMENT_ID);
        request.setResultIdentity(com.ruoyi.cmp.fakes.Fixtures.resultIdentity(
                CmpIds.sha256Hex(Fixtures.manifestBytes(defaultManifest()))));
        request.setSectionIds(java.util.Collections.singletonList("S1"));
        request.setIncludeDescendants(false);
        try
        {
            values.preview(Fixtures.DOCUMENT_ID, request);
            fail("漂移资产不得进入属性预览");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
        try
        {
            values.save(Fixtures.DOCUMENT_ID, request);
            fail("漂移资产不得保存属性");
        }
        catch (CmpException expected)
        {
            assertEquals(CmpResultService.INTEGRITY, expected.getErrorCode());
        }
        assertEquals("不得落任何 Value 行", 0, valueMapper.count());
    }

    /** R2-2 正例：完整发布下属性预览与保存都应成功。 */
    public void testR2_2CompletePublicationAllowsPreviewAndSave() throws Exception
    {
        CmpResultService resultService = verifiedJob();
        putPublishedObjects();
        com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper valueMapper =
                new com.ruoyi.cmp.fakes.FakeCmpPropertyValueMapper();
        CmpPropertyValueService values = new CmpPropertyValueService(
                documentMapper, parseJobMapper, valueMapper, resultService);
        com.ruoyi.cmp.dto.PropertyValueRequest request = new com.ruoyi.cmp.dto.PropertyValueRequest();
        request.setPropertyId(com.ruoyi.cmp.fakes.Fixtures.REQUIREMENT_ID);
        request.setBusinessObjectId(com.ruoyi.cmp.fakes.Fixtures.DOCUMENT_ID);
        request.setResultIdentity(com.ruoyi.cmp.fakes.Fixtures.resultIdentity(
                CmpIds.sha256Hex(Fixtures.manifestBytes(defaultManifest()))));
        request.setSectionIds(java.util.Collections.singletonList("S1"));
        request.setIncludeDescendants(false);
        assertNotNull("完整发布应可预览", values.preview(Fixtures.DOCUMENT_ID, request));
        assertNotNull("完整发布应可保存", values.save(Fixtures.DOCUMENT_ID, request));
        assertEquals(1, valueMapper.count());
    }

    private String resultServiceJobCmpId()
    {
        for (com.ruoyi.cmp.domain.CmpParseJob job : parseJobMapper.all())
        {
            if (Fixtures.DOCUMENT_ID.equals(job.getDocumentId()))
            {
                return job.getCmpJobId();
            }
        }
        throw new IllegalStateException("未找到测试任务");
    }
}
