package com.ruoyi.inventory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import com.ruoyi.inventory.client.HttpInventory909Client;
import com.ruoyi.inventory.config.Inventory909Properties;
import com.ruoyi.inventory.controller.Inventory909Controller;
import com.ruoyi.inventory.service.Inventory909OwnershipService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 HttpURLConnection 客户端 + 本地假 8848：验证流式下载、Content-Disposition 解析、
 * X-Operator/X-API-Key 注入，以及浏览器 Authorization/Cookie 不被转发。
 */
class Inventory909DownloadStreamingTest
{
    private static final String JOB_OK = "j_11111111111111111111111111111111";
    private static final String JOB_ERROR = "j_22222222222222222222222222222222";
    private static final String JOB_REDIRECT = "j_33333333333333333333333333333333";
    private static final byte[] ZIP = {0x50, 0x4b, 0x03, 0x04, 0x7f, 0x00, (byte) 0x86};

    private HttpServer upstream;
    private MockMvc mvc;
    private final AtomicReference<String> operator = new AtomicReference<String>();
    private final AtomicReference<String> apiKey = new AtomicReference<String>();
    private final AtomicReference<String> authorization = new AtomicReference<String>();
    private final AtomicReference<String> cookie = new AtomicReference<String>();

    @BeforeEach
    void startUpstream() throws IOException
    {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/api/v1/inventory909/jobs/" + JOB_OK + "/download",
                exchange -> handle(exchange, 200));
        upstream.createContext("/api/v1/inventory909/jobs/" + JOB_ERROR + "/download",
                exchange -> handle(exchange, 409));
        upstream.createContext("/api/v1/inventory909/jobs/" + JOB_REDIRECT + "/download",
                exchange -> handle(exchange, 302));
        upstream.start();

        Inventory909Properties properties = new Inventory909Properties();
        properties.getUpstream().setBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        properties.getUpstream().setApiKey("secret-909-key");
        Inventory909OwnershipService ownership = mock(Inventory909OwnershipService.class);
        when(ownership.requireOperator()).thenReturn("1001");
        mvc = MockMvcBuilders.standaloneSetup(new Inventory909Controller(
                new HttpInventory909Client(properties), ownership, properties)).build();
    }

    @AfterEach
    void stopUpstream()
    {
        upstream.stop(0);
    }

    private void handle(HttpExchange exchange, int status) throws IOException
    {
        try
        {
            operator.set(exchange.getRequestHeaders().getFirst("X-Operator"));
            apiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
            authorization.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            cookie.set(exchange.getRequestHeaders().getFirst(HttpHeaders.COOKIE));
            if (status == 200)
            {
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/zip");
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"inventory.zip\"; "
                                + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip");
                exchange.getResponseHeaders().set("X-Content-SHA256", "sha-909");
                exchange.sendResponseHeaders(200, ZIP.length);
                exchange.getResponseBody().write(ZIP);
            }
            else if (status == 409)
            {
                byte[] body = ("{\"error\":{\"code\":\"JOB_NOT_SUCCEEDED\",\"message\":\"任务尚未成功\","
                        + "\"role\":null,\"details\":{}}}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
                exchange.sendResponseHeaders(409, body.length);
                exchange.getResponseBody().write(body);
            }
            else
            {
                exchange.getResponseHeaders().set(HttpHeaders.LOCATION,
                        "http://minio.local/bucket/result.zip?X-Amz-Signature=demo");
                exchange.sendResponseHeaders(302, -1);
            }
        }
        finally
        {
            exchange.close();
        }
    }

    @Test
    void streamsZipParsesDispositionAndDoesNotForwardBrowserCredentials() throws Exception
    {
        mvc.perform(get("/inventory909/jobs/" + JOB_OK + "/download")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer browser-token")
                        .header("X-API-Key", "browser-supplied")
                        .header(HttpHeaders.COOKIE, "session=id")
                        .header("Idempotency-Key", "should-not-leak"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"inventory.zip\"; "
                                + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip"))
                .andExpect(header().string("X-Content-SHA256", "sha-909"))
                .andExpect(header().string("Content-Length", String.valueOf(ZIP.length)))
                .andExpect(content().bytes(ZIP));

        assertEquals("1001", operator.get());
        assertEquals("secret-909-key", apiKey.get());
        assertNull(authorization.get(), "浏览器 Authorization 不能透传给 8848");
        assertNull(cookie.get(), "浏览器 Cookie 不能透传给 8848");
    }

    @Test
    void passesThroughJobNotSucceededJson() throws Exception
    {
        mvc.perform(get("/inventory909/jobs/" + JOB_ERROR + "/download"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_SUCCEEDED"));
    }

    @Test
    void rejectsUpstreamRedirectInsteadOfLeakingLocation() throws Exception
    {
        mvc.perform(get("/inventory909/jobs/" + JOB_REDIRECT + "/download"))
                .andExpect(status().isBadGateway())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.error.code").value("BAD_RESPONSE"));
    }
}
