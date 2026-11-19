package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.ParseJobStatusView;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakePythonClient;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpQueryService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

/**
 * TASK-CMP-READ-PERFORMANCE-04 §5.1：终态读库与列表零回源（RP04 / RP07 的服务端部分）。
 *
 * 终态（SUCCEEDED / FAILED / CANCELLED）记录的 status 查询必须：
 * <ul>
 *   <li>Python 请求数 = 0（用"脚本耗尽的假客户端"作证：一旦回源即抛异常）；</li>
 *   <li>MinIO 请求数 = 0（用计数存储作证）；</li>
 *   <li>遗留 syncState=UNKNOWN 也不回源，且**不擅自改写成 SYNCED**（不伪造同步成功）。</li>
 * </ul>
 * 非终态仍可有界同步；完整查询（full）的资产核验不受终态短路影响。
 */
public class CmpReadPerformanceTest extends TestCase
{
    private FakeCmpParseJobMapper parseJobMapper;
    private CountingObjectStorage storage;
    private String manifestSha;

    @Override
    protected void setUp()
    {
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new CountingObjectStorage();
        ObjectNode manifest = Fixtures.manifest(Fixtures.structureBytes(),
                CmpIds.sha256Hex(Fixtures.structureBytes()));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        manifestSha = CmpIds.sha256Hex(manifestBytes);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
    }

    /** 构造一条 job 并写入；state 为空表示保持 Fixtures 默认（SUCCEEDED）。 */
    private CmpParseJob seedJob(String cmpJobId, String state, String syncState)
    {
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId(cmpJobId);
        if (state != null)
        {
            job.setNativeState(state);
        }
        if (syncState != null)
        {
            job.setSyncState(syncState);
        }
        parseJobMapper.insert(job);
        return job;
    }

    /** 空脚本假客户端：任何上游调用都会抛 IllegalStateException（可作"零回源"证据）。 */
    private static FakePythonClient silentClient()
    {
        return new FakePythonClient();
    }

    private CmpQueryService service(FakePythonClient client)
    {
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        CmpParseJobService parseJobService = new CmpParseJobService(new FakeCmpDocumentMapper(),
                parseJobMapper, client, resultService, new CmpProperties());
        return new CmpQueryService(parseJobMapper, client, parseJobService);
    }

    // ------------------------------------------------------------ RP04 终态短路

    public void testTerminalSuccessStatusDoesNotCallPythonOrStorage() throws Exception
    {
        seedJob("cmpj-rp04-succeeded0000000000000001", "SUCCEEDED", "SYNCED");
        storage.reset();
        CmpQueryService svc = service(silentClient());   // 一旦回源即抛异常
        ParseJobStatusView view = svc.getStatus("cmpj-rp04-succeeded0000000000000001");
        assertEquals("Python 请求数必须为 0", 0, storage.getCalls());
        assertEquals("SUCCEEDED", view.getNativeState());
        assertEquals("SYNCED", view.getSyncState());
        assertEquals(ParseJobStatusView.VERIFICATION_NOT_CHECKED, view.getResultVerification());
        assertEquals("轻量投影不得宣称结果可用", Boolean.FALSE, view.getResultAvailable());
    }

    public void testTerminalFailedStatusReadsDatabaseOnly() throws Exception
    {
        seedJob("cmpj-rp04-failed00000000000000000001", "FAILED", "SYNCED");
        storage.reset();
        ParseJobStatusView view = service(silentClient()).getStatus("cmpj-rp04-failed00000000000000000001");
        assertEquals(0, storage.getCalls());
        assertEquals("FAILED", view.getNativeState());
        assertEquals("FAILED".equals(view.getNativeState()) ? "终态 FAILED 读库展示" : "", "终态 FAILED 读库展示");
    }

    public void testTerminalCancelledStatusReadsDatabaseOnly() throws Exception
    {
        seedJob("cmpj-rp04-cancelled000000000000000001", "CANCELLED", "SYNCED");
        storage.reset();
        ParseJobStatusView view = service(silentClient()).getStatus("cmpj-rp04-cancelled000000000000000001");
        assertEquals(0, storage.getCalls());
        assertEquals("CANCELLED", view.getNativeState());
    }

    /** 终态 + 遗留 syncState=UNKNOWN：仍然不回源，且**不得**把 UNKNOWN 改成 SYNCED。 */
    public void testTerminalWithLegacyUnknownDoesNotResyncAndDoesNotFakeSuccess() throws Exception
    {
        seedJob("cmpj-rp04-legacy-unknown0000000000001", "SUCCEEDED", "UNKNOWN");
        storage.reset();
        ParseJobStatusView view = service(silentClient())
                .getStatus("cmpj-rp04-legacy-unknown0000000000001");
        assertEquals("遗留 UNKNOWN 不得触发回源", 0, storage.getCalls());
        assertEquals("不得把历史 UNKNOWN 改写成 SYNCED", "UNKNOWN", view.getSyncState());
        assertEquals("SUCCEEDED", view.getNativeState());
    }

    /** 按文档：FAILED 即使没结果引用也按失败展示，不改造成"还在解析"。 */
    public void testTerminalFailedWithoutResultRefStaysFailed() throws Exception
    {
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId("cmpj-rp04-failed-noref0000000000001");
        job.setNativeState("FAILED");
        job.setResultRefJobId(null);
        job.setResultRefAttemptNo(null);
        job.setResultManifestKey(null);
        job.setResultManifestSha256(null);
        parseJobMapper.insert(job);
        storage.reset();
        ParseJobStatusView view = service(silentClient()).getStatus(job.getCmpJobId());
        assertEquals(0, storage.getCalls());
        assertEquals("FAILED", view.getNativeState());
    }

    // ------------------------------------------------------------ 非终态仍有界同步

    public void testNonTerminalStillSyncsWithPython() throws Exception
    {
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId("cmpj-rp04-running00000000000000001");
        job.setNativeState("QUEUED");
        parseJobMapper.insert(job);
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view(Fixtures.JOB_ID, "RUNNING", Fixtures.DOCUMENT_ID));
        storage.reset();
        ParseJobStatusView view = service(client).getStatus(job.getCmpJobId());
        assertEquals("非终态允许有界同步：状态被刷新为 RUNNING", "RUNNING", view.getNativeState());
        assertEquals("同步仍不得触碰对象存储", 0, storage.getCalls());
        assertNotNull("成功同步须给出最近同步时间", view.getLastSyncedAt());
    }

    public void testNonTerminalUpstreamFailureKeepsLastKnownState() throws Exception
    {
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId("cmpj-rp04-runfail0000000000000001");
        job.setNativeState("RUNNING");
        parseJobMapper.insert(job);
        FakePythonClient client = new FakePythonClient()
                .thenThrow(new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "上游连接失败", null));
        storage.reset();
        ParseJobStatusView view = service(client).getStatus(job.getCmpJobId());
        assertEquals("UNKNOWN", view.getSyncState());
        assertEquals("连接失败保留最后已知 nativeState", "RUNNING", view.getNativeState());
        assertNull("失败不编造同步时间", view.getLastSyncedAt());
        assertEquals(0, storage.getCalls());
    }

    /** 记录调用通道的假客户端：证明 status 查询走**轻量通道**（statusParseJob）。 */
    private static class ChannelRecordingClient extends FakePythonClient
    {
        java.util.List<String> channels = new java.util.ArrayList<>();

        @Override
        public com.ruoyi.cmp.python.PythonJobView getParseJob(String jobId)
                throws CmpPythonException
        {
            channels.add("getParseJob");
            return super.getParseJob(jobId);
        }

        @Override
        public com.ruoyi.cmp.python.PythonJobView statusParseJob(String jobId)
                throws CmpPythonException
        {
            channels.add("statusParseJob");
            return super.getParseJob(jobId);
        }
    }

    /**
     * §5.1：轻量 status 查询必须走**有界时限通道**（{@code statusParseJob}），
     * 而不是普通 {@code getParseJob}。撤销该接线会让本用例失败。
     */
    public void testStatusQueryUsesBoundedChannel() throws Exception
    {
        CmpParseJob job = Fixtures.succeededJob(manifestSha);
        job.setCmpJobId("cmpj-rp08-channel00000000000000001");
        job.setNativeState("RUNNING");
        parseJobMapper.insert(job);
        ChannelRecordingClient client = new ChannelRecordingClient();
        client.thenReturn(FakePythonClient.view(Fixtures.JOB_ID, "RUNNING", Fixtures.DOCUMENT_ID));
        storage.reset();
        service(client).getStatus(job.getCmpJobId());
        assertEquals("status 查询必须走轻量通道（独立有界时限）",
                java.util.Collections.singletonList("statusParseJob"), client.channels);
        assertEquals(0, storage.getCalls());
    }

    // ------------------------------------------------------------ full 仍做完整核验

    /** 终态短路只作用于"状态同步"，full 的资产完整核验照做（不能拿数据库 SUCCEEDED 当可用）。 */
    public void testFullQueryStillVerifiesAssetsForTerminalJob() throws Exception
    {
        seedJob("cmpj-rp04-fullverify00000000000001", "SUCCEEDED", "SYNCED");
        storage.reset();
        ParseJobView view = service(silentClient()).get("cmpj-rp04-fullverify00000000000001");
        assertTrue("full 必须访问对象存储做完整核验", storage.getCalls() > 0);
        assertTrue("四条件成立时 full 结果可用", view.isResultAvailable());
    }

    /** 无关资产损坏时 full 仍拒绝（弱证据不得提升）。 */
    public void testFullQueryRejectsWhenAssetBytesTampered() throws Exception
    {
        seedJob("cmpj-rp04-fulltamper00000000000001", "SUCCEEDED", "SYNCED");
        // 同大小篡改资产字节
        storage.seed("cmp-assets", Fixtures.assetKey(), new byte[] {9, 9, 9, 4});
        ParseJobView view = service(silentClient()).get("cmpj-rp04-fulltamper00000000000001");
        assertFalse("资产字节被篡改时 full 不得宣称可用", view.isResultAvailable());
    }
}
