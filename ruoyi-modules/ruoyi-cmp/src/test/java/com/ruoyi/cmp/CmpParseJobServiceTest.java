package com.ruoyi.cmp;

import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.dto.ParseJobCreateRequest;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.fakes.FakeCmpDocumentMapper;
import com.ruoyi.cmp.fakes.FakeCmpParseJobMapper;
import com.ruoyi.cmp.fakes.FakeObjectStorage;
import com.ruoyi.cmp.fakes.FakePythonClient;
import com.ruoyi.cmp.fakes.Fixtures;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpResultService;
import junit.framework.TestCase;

/**
 * A4 幂等重放与上游错误映射（§4.2 / §5）
 */
public class CmpParseJobServiceTest extends TestCase
{
    private FakeCmpDocumentMapper documentMapper;
    private FakeCmpParseJobMapper parseJobMapper;
    private FakeObjectStorage storage;
    private CmpParseJobService service;

    @Override
    protected void setUp()
    {
        documentMapper = new FakeCmpDocumentMapper();
        parseJobMapper = new FakeCmpParseJobMapper();
        storage = new FakeObjectStorage();
        CmpProperties props = new CmpProperties();
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, props);
        service = new CmpParseJobService(documentMapper, parseJobMapper,
                new FakePythonClient(), resultService, props);
        documentMapper.insert(Fixtures.storedDocument());
    }

    private static ParseJobCreateRequest request(String key)
    {
        ParseJobCreateRequest request = new ParseJobCreateRequest();
        request.setIdempotencyKey(key);
        return request;
    }

    public void testReplaySameKeyReturnsSameRecord() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-replay00000000000000000000001", "QUEUED", Fixtures.DOCUMENT_ID));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, new CmpProperties());

        ParseJobView first = service.create(Fixtures.DOCUMENT_ID, request("idem-key-1234567890"));
        ParseJobView second = service.create(Fixtures.DOCUMENT_ID, request("idem-key-1234567890"));

        assertEquals("同键重放须返回同一 CMP 记录", first.getCmpJobId(), second.getCmpJobId());
        assertEquals("只持久化一条记录", 1, parseJobMapper.count());
        assertEquals("QUEUED", second.getNativeState());
        assertEquals("SYNCED", second.getSyncState());
    }

    public void testDifferentKeySameDocumentCreatesNewRecord() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-first000000000000000000000001", "QUEUED", Fixtures.DOCUMENT_ID))
                .thenReturn(FakePythonClient.view("pj-second00000000000000000000001", "QUEUED", Fixtures.DOCUMENT_ID));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, new CmpProperties());

        ParseJobView first = service.create(Fixtures.DOCUMENT_ID, request("idem-key-aaaaaaaaaaaa"));
        ParseJobView second = service.create(Fixtures.DOCUMENT_ID, request("idem-key-bbbbbbbbbbbb"));

        assertFalse("不同键须产生新记录", first.getCmpJobId().equals(second.getCmpJobId()));
        assertEquals(2, parseJobMapper.count());
    }

    public void testSameKeyDifferentDocumentConflicts() throws Exception
    {
        FakePythonClient client = new FakePythonClient()
                .thenReturn(FakePythonClient.view("pj-x0000000000000000000000000001", "QUEUED", Fixtures.DOCUMENT_ID));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, new CmpProperties());

        com.ruoyi.cmp.domain.CmpDocument other = Fixtures.storedDocument();
        other.setDocumentId("cmp-mvp-ffffffffffffffffffffffffffffffff");
        other.setSourceObjectKey("cmp-mvp-ffffffffffffffffffffffffffffffff/source.pdf");
        documentMapper.insert(other);

        service.create(Fixtures.DOCUMENT_ID, request("shared-key-00000001"));
        try
        {
            service.create("cmp-mvp-ffffffffffffffffffffffffffffffff", request("shared-key-00000001"));
            fail("同键不同文档须 409");
        }
        catch (CmpException expected)
        {
            assertEquals(409, expected.getHttpStatus());
            assertEquals("IDEMPOTENCY_CONFLICT", expected.getErrorCode());
        }
    }

    public void testInvalidKeyRejected() throws Exception
    {
        try
        {
            service.create(Fixtures.DOCUMENT_ID, request("short"));
            fail("过短幂等键须 400");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
        try
        {
            service.create(Fixtures.DOCUMENT_ID, request("bad key!"));
            fail("非法字符幂等键须 400");
        }
        catch (CmpException expected)
        {
            assertEquals(400, expected.getHttpStatus());
        }
    }

    public void testMissingDocumentRejected() throws Exception
    {
        try
        {
            service.create("cmp-mvp-ffffffffffffffffffffffffffffffff", request("idem-key-cccccccccccc"));
            fail("文档不存在须 404");
        }
        catch (CmpException expected)
        {
            assertEquals(404, expected.getHttpStatus());
            assertEquals("DOCUMENT_NOT_FOUND", expected.getErrorCode());
        }
    }

    // ---------------- 上游错误映射（§5） ----------------

    private ParseJobView createWithFailure(CmpPythonException failure) throws Exception
    {
        FakePythonClient client = new FakePythonClient().thenThrow(failure);
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, new CmpProperties());
        return service.create(Fixtures.DOCUMENT_ID, request("idem-key-upstream000001"));
    }

    public void testUpstream5xxMapsToUnknownNotFailed() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(503, "INTERNAL", "上游内部错误", null));
        assertEquals("5xx 须 UNKNOWN", "UNKNOWN", view.getSyncState());
        assertEquals("不得出现 FAILED", "UPSTREAM_UNAVAILABLE", view.getErrorCode());
        assertNull("native_state 不得改写", view.getNativeState());
        assertNull("不得产生 pythonJobId", view.getPythonJobId());
        assertFalse(view.isResultAvailable());
        assertEquals("须走 UNKNOWN 落库路径", 1, parseJobMapper.updateSyncUnknownCalls);
        assertEquals("CMP 记录已持久化", 1, parseJobMapper.count());
    }

    public void testUpstreamTimeoutMapsToUnknownNotFailed() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "连接超时", null));
        assertEquals("超时须 UNKNOWN", "UNKNOWN", view.getSyncState());
        assertEquals("UPSTREAM_UNAVAILABLE", view.getErrorCode());
        assertNull(view.getNativeState());
        assertFalse(view.isResultAvailable());
    }

    public void testUpstreamMalformedBodyMapsToUnknownNotFailed() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "响应体不合法", null));
        assertEquals("协议错误须 UNKNOWN", "UNKNOWN", view.getSyncState());
        assertEquals("UPSTREAM_PROTOCOL", view.getErrorCode());
        assertNull(view.getNativeState());
        assertFalse(view.isResultAvailable());
    }

    public void testUpstream400MapsRejectedPending() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(400, "INVALID_ARGUMENT", "参数非法", null));
        assertEquals("明确 4xx 响应非 UNKNOWN", "PENDING", view.getSyncState());
        assertEquals("UPSTREAM_REJECTED", view.getErrorCode());
        assertEquals(0, parseJobMapper.updateSyncUnknownCalls);
    }

    public void testUpstream429MapsBusyPending() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(429, "TOO_MANY_REQUESTS", "排队满", null));
        assertEquals("PENDING", view.getSyncState());
        assertEquals("UPSTREAM_BUSY", view.getErrorCode());
    }

    public void testUpstream401MapsAuthFailedPending() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(401, "UNAUTHENTICATED", "未认证", null));
        assertEquals("PENDING", view.getSyncState());
        assertEquals("UPSTREAM_AUTH_FAILED", view.getErrorCode());
    }

    public void testUpstream404MapsNotFoundPending() throws Exception
    {
        ParseJobView view = createWithFailure(
                new CmpPythonException(404, "JOB_NOT_FOUND", "任务不存在", null));
        assertEquals("PENDING", view.getSyncState());
        assertEquals("UPSTREAM_NOT_FOUND", view.getErrorCode());
    }

    public void testUpstreamSuccessMapsSynced() throws Exception
    {
        FakePythonClient client = new FakePythonClient().thenReturn(
                FakePythonClient.view("pj-ok0000000000000000000000000001", "QUEUED", Fixtures.DOCUMENT_ID));
        CmpResultService resultService = new CmpResultService(parseJobMapper, storage, new CmpProperties());
        service = new CmpParseJobService(documentMapper, parseJobMapper, client, resultService, new CmpProperties());

        ParseJobView view = service.create(Fixtures.DOCUMENT_ID, request("idem-key-success000001"));
        assertEquals("SYNCED", view.getSyncState());
        assertEquals("QUEUED", view.getNativeState());
        assertEquals("pj-ok0000000000000000000000000001", view.getPythonJobId());
    }
}
