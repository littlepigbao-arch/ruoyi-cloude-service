package com.ruoyi.cmp;

import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.python.HttpCmpPythonClient;
import com.ruoyi.cmp.python.PythonJobView;
import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * HttpCmpPythonClient 真实 HTTP 级别测试（127.0.0.1:0 回环）
 */
public class CmpHttpPythonClientTest extends TestCase
{
    private HttpServer server;

    @Override
    protected void tearDown()
    {
        if (server != null)
        {
            server.stop(0);
        }
    }

    private String startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/pdf/parse-jobs", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody())
        {
            out.write(bytes);
        }
    }

    private static String validViewJson()
    {
        return "{\"jobId\":\"pj-0123456789abcdef0123456789abcdef\",\"state\":\"QUEUED\","
                + "\"attemptNo\":1,\"documentId\":\"cmp-mvp-0123456789abcdef0123456789abcdef\","
                + "\"source\":{\"bucket\":\"cmp-source\",\"objectKey\":\"cmp-mvp-x/source.pdf\"}}";
    }

    public void test503ErrorBodyParsed() throws Exception
    {
        String base = startServer(exchange ->
        {
            respond(exchange, 503, "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\",\"traceId\":\"tr-1\"}}");
        });
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 2000);
        try
        {
            client.createParseJob("idem-key-ok0000001", "{}");
            fail("503 须抛 CmpPythonException");
        }
        catch (CmpPythonException expected)
        {
            assertEquals(503, expected.getHttpStatus());
            assertEquals("INTERNAL", expected.getErrorCode());
            assertEquals("tr-1", expected.getTraceId());
        }
    }

    public void test202ReturnsView() throws Exception
    {
        String base = startServer(exchange -> respond(exchange, 202, validViewJson()));
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 2000);
        PythonJobView view = client.createParseJob("idem-key-ok0000002", "{}");
        assertEquals("pj-0123456789abcdef0123456789abcdef", view.getJobId());
        assertEquals("QUEUED", view.getState());
    }

    public void testMalformedJsonBodyIsProtocolError() throws Exception
    {
        String base = startServer(exchange -> respond(exchange, 200, "not-json"));
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 2000);
        try
        {
            client.createParseJob("idem-key-ok0000003", "{}");
            fail("非法 JSON 须抛协议异常");
        }
        catch (CmpPythonException expected)
        {
            assertEquals(CmpPythonException.STATUS_PROTOCOL, expected.getHttpStatus());
        }
    }

    public void testMissingFieldsIsProtocolError() throws Exception
    {
        String base = startServer(exchange -> respond(exchange, 200, "{\"jobId\":\"pj-x\"}"));
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 2000);
        try
        {
            client.createParseJob("idem-key-ok0000004", "{}");
            fail("缺 state 须抛协议异常");
        }
        catch (CmpPythonException expected)
        {
            assertEquals(CmpPythonException.STATUS_PROTOCOL, expected.getHttpStatus());
        }
    }

    public void testTimeoutIsTransportError() throws Exception
    {
        String base = startServer(exchange ->
        {
            try
            {
                Thread.sleep(5000);
            }
            catch (InterruptedException ignore)
            {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, validViewJson());
        });
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 300);
        long start = System.currentTimeMillis();
        try
        {
            client.getParseJob("pj-0123456789abcdef0123456789abcdef");
            fail("超时须抛传输异常");
        }
        catch (CmpPythonException expected)
        {
            assertEquals(CmpPythonException.STATUS_TRANSPORT, expected.getHttpStatus());
        }
        long elapsed = System.currentTimeMillis() - start;
        assertTrue("应在读超时附近失败而非阻塞 5s", elapsed < 4000);
    }

    /**
     * TASK-CMP-READ-PERFORMANCE-04 §5.1：轻量 status 查询使用**独立的**短读取时限，
     * 同一客户端的完整查询仍用原时限。用真实回环 HTTP + 延迟响应证明"档位真的装在请求上"。
     */
    public void testStatusQueryUsesShorterReadTimeoutThanFullQuery() throws Exception
    {
        String base = startServer(exchange ->
        {
            try
            {
                Thread.sleep(800);
            }
            catch (InterruptedException ignore)
            {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, validViewJson());
        });
        // 完整时限 5s；轻量时限 300ms → 轻量必先超时，完整必成功
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 5000, 1000, 300);
        try
        {
            client.statusParseJob("pj-0123456789abcdef0123456789abcdef");
            fail("轻量 status 查询须在 300ms 读超时处失败");
        }
        catch (CmpPythonException expected)
        {
            assertEquals("超时须归为传输异常", CmpPythonException.STATUS_TRANSPORT,
                    expected.getHttpStatus());
        }
        // 完整查询仍用 5s 上限 → 800ms 延迟内成功
        assertNotNull("完整查询不得被轻量时限影响",
                client.getParseJob("pj-0123456789abcdef0123456789abcdef"));
    }

    /** 轻量时限缺省时回落为既有 connect/read（三参构造保持向后兼容）。 */
    public void testStatusQueryFallsBackToExistingTimeoutsWhenUnset() throws Exception
    {
        String base = startServer(exchange -> respond(exchange, 200, validViewJson()));
        HttpCmpPythonClient client = new HttpCmpPythonClient(base, 2000, 2000);
        assertNotNull("三参构造下轻量查询仍可正常工作",
                client.statusParseJob("pj-0123456789abcdef0123456789abcdef"));
    }
}
