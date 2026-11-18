package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.controller.CmpController;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.ParseJobStatusView;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakePythonClient;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpQueryService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

/**
 * TASK-CMP-STATUS-QUERY-03：view=status 轻量投影与 view/full 兼容（§3.2）。
 *
 * SQ04/SQ05 的服务层证明点：
 * <ul>
 *   <li>状态查询在真实 Service 链上**零次**对象存储访问；</li>
 *   <li>同一个任务用完整查询仍执行完整核验（对照）；</li>
 *   <li>轻量投影 resultVerification=NOT_CHECKED、resultAvailable=false，不得被当成可用；</li>
 *   <li>缺省 / full / status / 非法 view 的兼容与拒绝。</li>
 * </ul>
 */
public class CmpStatusQueryTest extends TestCase
{
    private FakeCmpParseJobMapper parseJobMapper;
    private CountingObjectStorage storage;
    private FakePythonClient pythonClient;
    private CmpQueryService queryService;
    private CmpParseJob job;

    @Override
    protected void setUp()
    {
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new CountingObjectStorage();

        // 与 CmpResultServiceTest 一致：四条件成立的一致发布
        ObjectNode manifest = Fixtures.manifest(Fixtures.structureBytes(),
                CmpIds.sha256Hex(Fixtures.structureBytes()));
        byte[] manifestBytes = Fixtures.manifestBytes(manifest);
        String manifestSha = CmpIds.sha256Hex(manifestBytes);
        storage.seed("cmp-structured", Fixtures.MANIFEST_KEY, manifestBytes);
        storage.seed("cmp-structured", Fixtures.STRUCTURE_KEY, Fixtures.structureBytes());
        storage.seed("cmp-assets", Fixtures.assetKey(), Fixtures.ASSET_BYTES);
        job = Fixtures.succeededJob(manifestSha);
        parseJobMapper.insert(job);

        pythonClient = new FakePythonClient()
                .thenReturn(FakePythonClient.succeeded(Fixtures.JOB_ID, Fixtures.DOCUMENT_ID,
                        Fixtures.MANIFEST_KEY, manifestSha));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        CmpParseJobService parseJobService = new CmpParseJobService(new FakeCmpDocumentMapper(),
                parseJobMapper, pythonClient, resultService, new CmpProperties());
        queryService = new CmpQueryService(parseJobMapper, pythonClient, parseJobService);
    }

    /** SQ04：状态查询不访问任何对象存储操作。 */
    public void testStatusQueryNeverTouchesObjectStorage() throws Exception
    {
        storage.reset();
        ParseJobStatusView status = queryService.getStatus(job.getCmpJobId());
        assertEquals("轻量状态查询不得读取/stat 任何对象", 0, storage.getCalls());
        assertEquals(ParseJobStatusView.VERIFICATION_NOT_CHECKED, status.getResultVerification());
        assertEquals(Boolean.FALSE, status.getResultAvailable());
        assertEquals("SUCCEEDED", status.getNativeState());
        assertEquals("SYNCED", status.getSyncState());
        assertEquals(Fixtures.JOB_ID, status.getResultRef().getJobId());
        assertEquals(Integer.valueOf(Fixtures.ATTEMPT_NO), status.getResultRef().getAttemptNo());
        assertEquals(Fixtures.MANIFEST_KEY, status.getPublishedManifestKey());
        assertEquals(CmpIds.sha256Hex(Fixtures.manifestBytes(Fixtures.manifest(Fixtures.structureBytes(),
                CmpIds.sha256Hex(Fixtures.structureBytes())))), status.getPublishedManifestSha256());
        assertNotNull("成功同步须给出最近同步时间", status.getLastSyncedAt());
    }

    /** SQ05 对照：同一个任务的完整查询仍执行完整核验（访问存储且 resultAvailable=true）。 */
    public void testFullQueryStillVerifiesAndTouchesStorage() throws Exception
    {
        storage.reset();
        ParseJobView full = queryService.get(job.getCmpJobId());
        assertTrue("完整查询须访问对象存储做完整核验", storage.getCalls() > 0);
        assertTrue("四条件成立时完整查询 resultAvailable=true", full.isResultAvailable());
    }

    /** SQ05：上游同步失败 → UNKNOWN，且仍不访问存储、不伪造可用。 */
    public void testStatusQueryUpstreamFailureIsUnknownNotFailed() throws Exception
    {
        FakePythonClient failing = new FakePythonClient()
                .thenThrow(new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "上游连接失败", null));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        CmpParseJobService parseJobService = new CmpParseJobService(new FakeCmpDocumentMapper(),
                parseJobMapper, failing, resultService, new CmpProperties());
        CmpQueryService svc = new CmpQueryService(parseJobMapper, failing, parseJobService);

        storage.reset();
        ParseJobStatusView status = svc.getStatus(job.getCmpJobId());
        assertEquals("同步失败也不得读取对象存储", 0, storage.getCalls());
        assertEquals("UNKNOWN", status.getSyncState());
        assertEquals("同步失败不得改写 nativeState", "SUCCEEDED", status.getNativeState());
        assertEquals("UPSTREAM_UNAVAILABLE", status.getErrorCode());
        assertEquals(Integer.valueOf(CmpPythonException.STATUS_TRANSPORT), status.getUpstreamHttpStatus());
        assertNull("同步失败不编造最近成功时间", status.getLastSyncedAt());
        assertEquals(ParseJobStatusView.VERIFICATION_NOT_CHECKED, status.getResultVerification());
        assertEquals(Boolean.FALSE, status.getResultAvailable());
    }

    /** SQ05：无 Python 身份（PENDING）时只读库，不调上游。 */
    public void testStatusQueryWithoutPythonIdDoesNotCallUpstream() throws Exception
    {
        CmpParseJob pending = Fixtures.succeededJob("0000");
        pending.setCmpJobId("cmpj-test000000000000000000000002");
        pending.setPythonJobId(null);
        pending.setSyncState("PENDING");
        pending.setNativeState(null);
        parseJobMapper.insert(pending);

        FakePythonClient none = new FakePythonClient(); // 无预置响应：被调用即抛错
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        CmpParseJobService parseJobService = new CmpParseJobService(new FakeCmpDocumentMapper(),
                parseJobMapper, none, resultService, new CmpProperties());
        CmpQueryService svc = new CmpQueryService(parseJobMapper, none, parseJobService);

        storage.reset();
        ParseJobStatusView status = svc.getStatus(pending.getCmpJobId());
        assertEquals(0, storage.getCalls());
        assertEquals("PENDING", status.getSyncState());
        assertNull(status.getNativeState());
    }

    /** 不存在的任务：与完整查询同一 404 语义。 */
    public void testStatusQueryMissingJobIs404() throws Exception
    {
        try
        {
            queryService.getStatus("cmpj-does-not-exist");
            fail("不存在任务须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("PARSE_JOB_NOT_FOUND", expected.getErrorCode());
        }
    }

    /** SQ05：缺省 / full / whitespace / status 合法；其余拒绝。 */
    public void testViewParamNormalization() throws Exception
    {
        assertEquals(CmpController.VIEW_FULL, CmpController.normalizeView(null));
        assertEquals(CmpController.VIEW_FULL, CmpController.normalizeView(""));
        assertEquals(CmpController.VIEW_FULL, CmpController.normalizeView("   "));
        assertEquals(CmpController.VIEW_FULL, CmpController.normalizeView("full"));
        assertEquals(CmpController.VIEW_STATUS, CmpController.normalizeView("status"));
        assertEquals(CmpController.VIEW_STATUS, CmpController.normalizeView(" status "));

        // 前后空白合法（treated as full），其余不做猜测式归一
        assertEquals(CmpController.VIEW_FULL, CmpController.normalizeView("full "));

        String[] invalid = new String[] {"sta", "fullx", "STATUS", "Status", "s", "1", "status,full", "null"};
        for (String v : invalid)
        {
            try
            {
                CmpController.normalizeView(v);
                fail("非法 view 须 400：" + v);
            }
            catch (CmpException expected)
            {
                assertEquals(400, expected.getHttpStatus());
                assertEquals("INVALID_VIEW", expected.getErrorCode());
            }
        }
    }
}
