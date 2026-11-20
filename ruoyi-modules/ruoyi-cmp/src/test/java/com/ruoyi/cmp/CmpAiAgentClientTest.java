package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.ai.CmpAiException;
import com.ruoyi.cmp.ai.HttpCmpAiClient;
import com.ruoyi.cmp.config.CmpProperties;
import com.sun.net.httpserver.HttpServer;
import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TASK-CMP-AI-AGENT-06 AG03：Java 出站客户端对接"平台智能体"形态的本机 HTTP 替身。
 *
 * 覆盖（对应任务书 §4）：
 * <ul>
 * <li>真实出站协议：完整路径、智能体标识位置（QUERY/HEADER/BODY）、服务鉴权（HEADER Bearer）、</li>
 * <li>结果提取：结果包在 {@code data.output} 的 JSON 文本里（resultPath + resultParseText）；</li>
 * <li>标题数据边界：请求体只含 schemaVersion/requestId/sourceTree/formalTree，无正文/资产/凭据；</li>
 * <li>失败降级：鉴权失败（401）、错误标识（400）、超时、超出响应上限、缺配置、结果字段缺失。</li>
 * </ul>
 *
 * 全部在本机回环（127.0.0.1 随机端口），不访问真实 AI 平台。
 *
 * @author ruoyi
 */
public class CmpAiAgentClientTest extends TestCase
{
    private HttpServer server;
    private int port;
    private final List<Map<String, Object>> seen = new ArrayList<>();
    private volatile int status = 200;
    private volatile String body = "";
    private volatile long delayMs = 0;

    @Override
    protected void setUp() throws Exception
    {
        seen.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] req = readAll(exchange.getRequestBody());
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("method", exchange.getRequestMethod());
            rec.put("path", exchange.getRequestURI().getPath());
            rec.put("query", exchange.getRequestURI().getRawQuery());
            rec.put("agentIdHeader", exchange.getRequestHeaders().getFirst("agentId"));
            rec.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            rec.put("body", new String(req, StandardCharsets.UTF_8));
            seen.add(rec);
            if (delayMs > 0)
            {
                try
                {
                    Thread.sleep(delayMs);
                }
                catch (InterruptedException ignored)
                {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] resp = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, resp.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(resp);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @Override
    protected void tearDown()
    {
        if (server != null)
        {
            server.stop(0);
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1)
        {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 两棵最小标题树（仅协议字段）。 */
    private ObjectNode wire(String requestId)
    {
        ObjectNode root = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        root.put("schemaVersion", 1);
        root.put("requestId", requestId);
        ObjectNode src = root.putArray("sourceTree").addObject();
        src.put("sectionId", "S002");
        src.put("number", "1.1");
        src.put("title", "适用范围");
        src.putArray("children");
        ArrayNode formal = root.putArray("formalTree");
        ObjectNode g = formal.addObject();
        g.put("groupId", "CMP-G01");
        g.put("number", "A.1");
        g.put("title", "A.1 概述");
        ObjectNode leaf = g.putArray("children").addObject();
        leaf.put("propertyId", "CMP-REQ-0001");
        leaf.put("title", "目的和范围");
        return root;
    }

    /** 平台形态响应：结果包在 data.output 的 JSON 文本里。 */
    private String platformResponse(String requestId, String decision)
    {
        String inner = "{\"schemaVersion\":1,\"requestId\":\"" + requestId + "\",\"decisions\":["
                + "{\"propertyId\":\"CMP-REQ-0001\",\"decision\":\"" + decision + "\","
                + "\"sectionIds\":[\"S002\"],\"reasonCode\":\"CLEAR_TITLE_MATCH\"}]}";
        return "{\"code\":200,\"msg\":\"ok\",\"data\":{\"output\":"
                + "\"" + inner.replace("\"", "\\\"") + "\"}}";
    }

    private HttpCmpAiClient client(String parentPath, String agentId, String agentLoc,
                                   String authMode, String token, String resultPath, boolean parseText,
                                   int maxResponseBytes)
    {
        return new HttpCmpAiClient("http://127.0.0.1:" + port, parentPath, "POST",
                agentId, agentLoc, "agentId", authMode, "Authorization", "Bearer ",
                token, null, resultPath, parseText,
                2000, 2000, maxResponseBytes, 0);
    }

    // ---------------- 1) 协议适配：路径 / 标识 / 鉴权 / 结果提取 ----------------

    public void testAgentProtocolPathIdAndAuth()
    {
        body = platformResponse("req-1", "MATCHED");
        HttpCmpAiClient c = client("/api/v1/agents/{id}/run".replace("{id}", "AG-001"),
                "AG-001", "HEADER", "HEADER", "tok-abc", "data.output", true, 1 << 20);
        try
        {
            ObjectNode out = c.call(wire("req-1"));
            // 结果已从 data.output 的 JSON 文本中提取
            assertEquals(1, out.path("decisions").size());
            assertEquals("MATCHED", out.path("decisions").get(0).path("decision").asText());
            assertEquals("S002", out.path("decisions").get(0).path("sectionIds").get(0).asText());
        }
        catch (CmpAiException e)
        {
            fail("合法协议不应失败: " + e.getErrorCode() + " " + e.getMessage());
            return;
        }
        Map<String, Object> rec = seen.get(0);
        assertEquals("POST", rec.get("method"));
        assertEquals("必须调用配置的完整路径", "/api/v1/agents/AG-001/run", rec.get("path"));
        assertEquals("智能体标识须按 HEADER 下发", "AG-001", rec.get("agentIdHeader"));
        assertEquals("服务鉴权须按配置注入", "Bearer tok-abc", rec.get("authorization"));
    }

    public void testAgentIdInQueryAndBody()
    {
        body = platformResponse("req-q", "MATCHED");
        HttpCmpAiClient q = client("/agent/run", "AG-Q", "QUERY", "NONE", null,
                "data.output", true, 1 << 20);
        try
        {
            q.call(wire("req-q"));
        }
        catch (CmpAiException e)
        {
            fail("QUERY 位置不应失败: " + e.getMessage());
        }
        assertTrue("query 须含 agentId", String.valueOf(seen.get(0).get("query")).contains("agentId=AG-Q"));

        seen.clear();
        HttpCmpAiClient b = client("/agent/run", "AG-B", "BODY", "NONE", null,
                "data.output", true, 1 << 20);
        try
        {
            b.call(wire("req-q"));
        }
        catch (CmpAiException e)
        {
            fail("BODY 位置不应失败: " + e.getMessage());
        }
        String sent = String.valueOf(seen.get(0).get("body"));
        assertTrue("body 须含 agentId 字段", sent.contains("\"agentId\":\"AG-B\""));
        assertTrue("body 须仍含两棵树", sent.contains("sourceTree") && sent.contains("formalTree"));
    }

    // ---------------- 2) 标题数据边界 ----------------

    public void testRequestCarriesOnlyTitleTrees()
    {
        body = platformResponse("req-2", "MATCHED");
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "", false, 1 << 20);
        try
        {
            c.call(wire("req-2"));
        }
        catch (CmpAiException e)
        {
            fail("不应失败: " + e.getMessage());
        }
        String sent = String.valueOf(seen.get(0).get("body"));
        for (String forbidden : new String[] {"directBlockIds", "blocks", "assets",
                "objectKey", "sha256", "manifestSha256", "password", "Bearer"})
        {
            assertFalse("请求体不得含 " + forbidden, sent.contains(forbidden));
        }
    }

    // ---------------- 3) 失败分类与降级 ----------------

    public void testAuthFailureIsClassified()
    {
        status = 401;
        body = "{\"error\":\"unauthorized\"}";
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "HEADER", "bad", "", false, 1 << 20);
        try
        {
            c.call(wire("req-3"));
            fail("401 须失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_AUTH", e.getErrorCode());
        }
    }

    public void testMissingCredentialIsNotConfigured()
    {
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "HEADER", null, "", false, 1 << 20);
        try
        {
            c.call(wire("req-4"));
            fail("缺凭据须可恢复失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
            assertEquals("缺凭据不得发出请求", 0, seen.size());
        }
    }

    public void testMissingBaseUrlIsNotConfigured()
    {
        HttpCmpAiClient c = new HttpCmpAiClient("", 1000, 1000, 1 << 20);
        try
        {
            c.call(wire("req-5"));
            fail("缺地址须可恢复失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
        }
    }

    public void testTimeoutIsTransport()
    {
        delayMs = 800;
        body = platformResponse("req-6", "MATCHED");
        HttpCmpAiClient c = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "POST",
                "", "NONE", "agentId", "NONE", "Authorization", "", null, null,
                "data.output", true, 300, 300, 1 << 20, 0);
        try
        {
            c.call(wire("req-6"));
            fail("超时须失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_TRANSPORT", e.getErrorCode());
        }
    }

    public void testResponseOverLimitIsProtocol()
    {
        body = platformResponse("req-7", "MATCHED");
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "", false, 32);
        try
        {
            c.call(wire("req-7"));
            fail("超限须失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }
    }

    public void testRequestOverLimitRejectedBeforeSend()
    {
        body = platformResponse("req-8", "MATCHED");
        HttpCmpAiClient c = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "POST",
                "", "NONE", "agentId", "NONE", "Authorization", "", null, null,
                "", false, 2000, 2000, 1 << 20, 16);
        try
        {
            c.call(wire("req-8"));
            fail("请求超限须在发包前拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
            assertEquals("超限请求不得发出", 0, seen.size());
        }
    }

    public void testMissingResultFieldIsProtocol()
    {
        body = "{\"code\":200,\"data\":{}}";
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "data.output", true, 1 << 20);
        try
        {
            c.call(wire("req-9"));
            fail("缺结果字段须失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }
    }

    public void testBadJsonIsProtocol()
    {
        body = "not-json";
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "", false, 1 << 20);
        try
        {
            c.call(wire("req-10"));
            fail("非 JSON 须失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }
    }

    // ---------------- 4) 配置装配（凭据只来自环境变量） ----------------

    public void testFromPropertiesUsesEnvCredentials()
    {
        CmpProperties props = new CmpProperties();
        props.getAi().setBaseUrl("http://127.0.0.1:" + port);
        props.getAi().setPath("/agent/run");
        props.getAi().setAgentId("AG-ENV");
        props.getAi().setAgentIdLocation("HEADER");
        props.getAi().setAuthMode("HEADER");
        props.getAi().setAuthPrefix("Bearer ");
        // 环境变量名（未设置时应有可恢复失败，而不是发出无凭据请求）
        props.getAi().setTokenEnv("CMP_AG06_TOKEN_MISSING");
        HttpCmpAiClient c = HttpCmpAiClient.from(props);
        try
        {
            c.call(wire("req-11"));
            fail("环境变量未设置须可恢复失败");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
            assertEquals(0, seen.size());
        }
    }

    // ---------------- r1 复核整改：配置枚举校验与严格 JSON ----------------

    /** r1-P1：鉴权模式写错（HEAEDR）必须在发包前拒绝，零请求。 */
    public void testUnknownAuthModeRejectedBeforeSend()
    {
        body = platformResponse("req-r1a", "MATCHED");
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "HEAEDR", "tok", "", false, 1 << 20);
        try
        {
            c.call(wire("req-r1a"));
            fail("非法鉴权模式须在发包前拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
            assertEquals("非法鉴权配置不得发出任何请求", 0, seen.size());
        }
    }

    /** r1-P2：配置 GET 必须在发包前拒绝（本客户端总是携带请求体）。 */
    public void testGetMethodRejectedBeforeSend()
    {
        body = platformResponse("req-r1b", "MATCHED");
        HttpCmpAiClient c = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "GET",
                "", "NONE", "agentId", "NONE", "Authorization", "", null, null,
                "", false, 2000, 2000, 1 << 20, 0);
        try
        {
            c.call(wire("req-r1b"));
            fail("GET 须在发包前拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
            assertEquals("不支持的方法不得发出请求", 0, seen.size());
        }
    }

    /** r1-P2（对照）：POST/PUT 实际发出的 HTTP 方法与配置一致。 */
    public void testPostAndPutMethodMatchConfiguration() throws Exception
    {
        body = platformResponse("req-r1c", "MATCHED");
        HttpCmpAiClient post = client("/agent/run", "", "NONE", "NONE", null, "", false, 1 << 20);
        try
        {
            post.call(wire("req-r1c"));
        }
        catch (CmpAiException e)
        {
            fail("POST 不应失败: " + e.getMessage());
        }
        assertEquals("POST", seen.get(0).get("method"));

        seen.clear();
        HttpCmpAiClient put = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "PUT",
                "", "NONE", "agentId", "NONE", "Authorization", "", null, null,
                "", false, 2000, 2000, 1 << 20, 0);
        try
        {
            put.call(wire("req-r1c"));
        }
        catch (CmpAiException e)
        {
            fail("PUT 不应失败: " + e.getMessage());
        }
        assertEquals("PUT", seen.get(0).get("method"));
    }

    /** r1-P2：内层结果文本必须恰含一个 JSON 对象；尾随说明与第二个 JSON 值均拒绝。 */
    public void testInnerResultTextMustBeSingleJsonObject()
    {
        // ① 尾随说明文字
        body = "{\"code\":200,\"data\":{\"output\":\"{\\\"schemaVersion\\\":1,\\\"requestId\\\":\\\"r\\\",\\\"decisions\\\":[]}\\n说明：以上为结果\"}}";
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "data.output", true, 1 << 20);
        try
        {
            c.call(wire("req-r1d"));
            fail("尾随说明文字须拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }
        // ② 第二个 JSON 值
        body = "{\"code\":200,\"data\":{\"output\":\"{\\\"schemaVersion\\\":1}\\n{\\\"schemaVersion\\\":2}\"}}";
        try
        {
            c.call(wire("req-r1e"));
            fail("第二个 JSON 值须拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }
        // ③ 对照：完整单一对象须通过
        body = platformResponse("req-r1f", "MATCHED");
        HttpCmpAiClient ok = client("/agent/run", "", "NONE", "NONE", null, "data.output", true, 1 << 20);
        try
        {
            ObjectNode out = ok.call(wire("req-r1f"));
            assertEquals("完整单一 JSON 对象应可用", 1, out.path("decisions").size());
        }
        catch (CmpAiException e)
        {
            fail("完整对象不应失败: " + e.getMessage());
        }
    }

    // ---------------- r2 复核整改：外层严格单对象 + 头名冲突 ----------------

    /** r2-P2：外层响应后附说明文字 / 第二个 JSON 值一律拒绝（含正常对照）。 */
    public void testOuterResponseMustBeSingleJsonObject()
    {
        HttpCmpAiClient c = client("/agent/run", "", "NONE", "NONE", null, "", false, 1 << 20);

        // ① 尾部说明文字
        body = platformResponse("req-r2a", "MATCHED") + "\n说明：以上为配对结果。";
        try
        {
            c.call(wire("req-r2a"));
            fail("外层尾随说明文字须拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }

        // ② 第二个 JSON 值
        body = platformResponse("req-r2b", "MATCHED") + " {\"code\":200}";
        try
        {
            c.call(wire("req-r2b"));
            fail("外层第二个 JSON 值须拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_PROTOCOL", e.getErrorCode());
        }

        // ③ 对照：正常单对象必须通过（包裹形态需配 resultPath）
        body = platformResponse("req-r2c", "MATCHED");
        HttpCmpAiClient withPath = client("/agent/run", "", "NONE", "NONE", null,
                "data.output", true, 1 << 20);
        try
        {
            ObjectNode out = withPath.call(wire("req-r2c"));
            assertEquals("正常单对象应可用", 1, out.path("decisions").size());
        }
        catch (CmpAiException e)
        {
            fail("正常响应不应失败: " + e.getMessage());
        }
    }

    /** r2-P2：标识头与鉴权头同名（大小写无关）须在出站前拒绝，零请求。 */
    public void testHeaderNameCollisionRejectedBeforeSend()
    {
        body = platformResponse("req-r2d", "MATCHED");
        // 标识头写 authorization（小写），鉴权头写 Authorization（标准大小写）
        HttpCmpAiClient c = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "POST",
                "AG-001", "HEADER", "authorization", "HEADER", "Authorization", "Bearer ",
                "tok", null, "", false, 2000, 2000, 1 << 20, 0);
        try
        {
            c.call(wire("req-r2d"));
            fail("头名冲突须在出站前拒绝");
        }
        catch (CmpAiException e)
        {
            assertEquals("AI_FILL_NOT_CONFIGURED", e.getErrorCode());
            assertEquals("头名冲突不得发出任何请求", 0, seen.size());
        }
    }

    /** r2-P2（对照）：不同头名时标识与鉴权各自独立下发。 */
    public void testDistinctHeadersBothSent()
    {
        body = platformResponse("req-r2e", "MATCHED");
        HttpCmpAiClient c = new HttpCmpAiClient("http://127.0.0.1:" + port, "/agent/run", "POST",
                "AG-001", "HEADER", "agentId", "HEADER", "Authorization", "Bearer ",
                "tok", null, "", false, 2000, 2000, 1 << 20, 0);
        try
        {
            c.call(wire("req-r2e"));
        }
        catch (CmpAiException e)
        {
            fail("不同头名不应失败: " + e.getMessage());
        }
        // 桩按固定名 agentId 读取标识头，这里用同一名字避免测试与产品口径混淆
        assertEquals("AG-001", seen.get(0).get("agentIdHeader"));
        assertEquals("Bearer tok", seen.get(0).get("authorization"));
    }
}
