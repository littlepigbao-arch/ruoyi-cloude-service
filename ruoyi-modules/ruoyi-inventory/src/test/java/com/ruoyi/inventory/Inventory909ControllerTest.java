package com.ruoyi.inventory;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import com.ruoyi.inventory.client.HttpInventory909Client;
import com.ruoyi.inventory.client.Inventory909Client;
import com.ruoyi.inventory.client.Inventory909Download;
import com.ruoyi.inventory.config.Inventory909Properties;
import com.ruoyi.inventory.controller.Inventory909Controller;
import com.ruoyi.inventory.service.Inventory909OwnershipException;
import com.ruoyi.inventory.service.Inventory909OwnershipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 909 Controller：路由/参数、上传上限、归属前置校验、4xx 业务错误透传、下载头解析与 5xx 映射。
 * 上游用替身（不依赖真实 8848）；未配置/不可达用真实 HttpInventory909Client 验证 503 映射。
 */
class Inventory909ControllerTest
{
    private static final String FILE = "f_22222222222222222222222222222222";
    private static final String JOB = "j_11111111111111111111111111111111";
    private static final String DOWNLOAD_PATH = "/jobs/" + JOB + "/download";

    private final Inventory909Client client = mock(Inventory909Client.class);
    private final Inventory909OwnershipService ownership = mock(Inventory909OwnershipService.class);

    private Inventory909Properties properties;
    private MockMvc mvc;

    @BeforeEach
    void setUp()
    {
        properties = new Inventory909Properties();
        when(ownership.requireOperator()).thenReturn("1001");
        mvc = MockMvcBuilders.standaloneSetup(
                new Inventory909Controller(client, ownership, properties)).build();
    }

    private static byte[] utf8(String text)
    {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] uploadResponse()
    {
        return utf8("{\"file_id\":\"" + FILE + "\",\"role\":\"cpc_sspl\",\"name\":\"cpc_sspl.xlsx\","
                + "\"bytes\":5157,\"sha256\":\"83a4\",\"created_at\":\"2026-12-09T15:00:00+08:00\"}");
    }

    private static String submitRequest()
    {
        return "{\"outputs\":[\"sspl\"],\"sspl_groups\":[\"cpc\"],\"package_kind\":\"partial\","
                + "\"params\":{\"file_no\":\"973HZ2278\",\"version\":\"B\",\"msn\":\"10216\","
                + "\"eff\":\"10220\",\"config_as_of\":\"2026-09-14\"},"
                + "\"files\":{\"cpc_sspl\":\"" + FILE + "\"}}";
    }

    private static byte[] acceptedResponse()
    {
        return utf8("{\"job_id\":\"" + JOB + "\",\"status\":\"queued\",\"replayed\":false,"
                + "\"status_url\":\"/api/v1/inventory909/jobs/" + JOB + "\"}");
    }

    @Test
    void uploadForwardsMultipartAndRecordsFileOwner() throws Exception
    {
        byte[] multipart = utf8("--b\r\nContent-Disposition: form-data; name=\"role\"\r\n\r\ncpc_sspl\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.xlsx\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\nDATA\r\n--b--\r\n");
        when(client.exchange(eq("POST"), eq("/uploads"), eq("1001"), isNull(),
                eq("multipart/form-data; boundary=b"), eq(multipart)))
                .thenReturn(new Inventory909Client.JsonResponse(201, "application/json", uploadResponse()));

        mvc.perform(post("/inventory909/uploads")
                        .contentType("multipart/form-data; boundary=b").content(multipart))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.file_id").value(FILE));
        verify(ownership).recordFile(FILE);
    }

    @Test
    void uploadRejectsOversizeBeforeCallingUpstream() throws Exception
    {
        properties.setMaxUploadBytes(4);
        mvc.perform(post("/inventory909/uploads")
                        .contentType("multipart/form-data; boundary=b")
                        .content(utf8("0123456789")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("FILE_TOO_LARGE"));
        verifyNoInteractions(client);
    }

    @Test
    void uploadWithoutFileIdIsBadGateway() throws Exception
    {
        when(client.exchange(anyString(), eq("/uploads"), anyString(), isNull(), any(), any()))
                .thenReturn(new Inventory909Client.JsonResponse(201, "application/json",
                        utf8("{\"role\":\"cpc_sspl\"}")));
        mvc.perform(post("/inventory909/uploads")
                        .contentType("multipart/form-data; boundary=b").content(utf8("--b--")))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("BAD_RESPONSE"));
        verify(ownership, never()).recordFile(anyString());
    }

    @Test
    void submitChecksFileOwnershipThenRecordsJob() throws Exception
    {
        byte[] body = utf8(submitRequest());
        when(client.exchange(eq("POST"), eq("/jobs"), eq("1001"), eq("key-1"),
                eq(MediaType.APPLICATION_JSON_VALUE), eq(body)))
                .thenReturn(new Inventory909Client.JsonResponse(202, "application/json", acceptedResponse()));

        mvc.perform(post("/inventory909/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-1")
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job_id").value(JOB));
        verify(ownership).requireFilesOwned(Arrays.asList(FILE));
        verify(ownership).recordJob(JOB);
    }

    @Test
    void submitRejectsUnownedFileBeforeCallingUpstream() throws Exception
    {
        doThrow(Inventory909OwnershipException.notFound()).when(ownership).requireFilesOwned(anyList());
        mvc.perform(post("/inventory909/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-2")
                        .content(utf8(submitRequest())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        verifyNoInteractions(client);
    }

    @Test
    void submitPassesThroughBusinessErrorWithoutRecordingJob() throws Exception
    {
        String missingRole = "{\"error\":{\"code\":\"MISSING_ROLE\",\"message\":\"缺少必需角色\","
                + "\"role\":\"ideal_single\",\"details\":{\"missing\":[\"ideal_single\"]}}}";
        when(client.exchange(eq("POST"), eq("/jobs"), eq("1001"), eq("key-3"), anyString(), any()))
                .thenReturn(new Inventory909Client.JsonResponse(400, "application/json", utf8(missingRole)));

        mvc.perform(post("/inventory909/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-3")
                        .content(utf8(submitRequest())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("MISSING_ROLE"))
                .andExpect(jsonPath("$.error.role").value("ideal_single"))
                .andExpect(jsonPath("$.error.details.missing[0]").value("ideal_single"));
        verify(ownership, never()).recordJob(anyString());
    }

    @Test
    void statusUsesPathVariableAndOwner() throws Exception
    {
        when(client.exchange(eq("GET"), eq("/jobs/" + JOB), eq("1001"), isNull(), isNull(), isNull()))
                .thenReturn(new Inventory909Client.JsonResponse(200, "application/json",
                        utf8("{\"job_id\":\"" + JOB + "\",\"status\":\"succeeded\"}")));

        mvc.perform(get("/inventory909/jobs/" + JOB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("succeeded"));
        verify(ownership).requireJobOwned(JOB);
    }

    @Test
    void rejectsMalformedJobId() throws Exception
    {
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 81; i++)
        {
            tooLong.append('a');
        }
        mvc.perform(get("/inventory909/jobs/" + tooLong))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_PARAM"));
        verifyNoInteractions(client);
    }

    @Test
    void downloadStreamsZipAndRebuildsContentDisposition() throws Exception
    {
        byte[] zip = {0x50, 0x4b, 0x03, 0x04, 0x01, 0x02};
        String upstreamHeader = "attachment; filename=\"inventory.zip\"; "
                + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip";
        when(client.open(DOWNLOAD_PATH, "1001")).thenReturn(Inventory909Download.stream(200, "application/zip",
                upstreamHeader, zip.length, "abc123", new ByteArrayInputStream(zip), null));

        mvc.perform(get("/inventory909/jobs/" + JOB + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"inventory.zip\"; "
                                + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip"))
                .andExpect(header().string("X-Content-SHA256", "abc123"))
                .andExpect(header().string("Content-Length", String.valueOf(zip.length)))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().bytes(zip));
        verify(ownership).requireJobOwned(JOB);
    }

    @Test
    void downloadWithoutDispositionUsesAsciiFallback() throws Exception
    {
        byte[] zip = {1, 2, 3};
        when(client.open(DOWNLOAD_PATH, "1001")).thenReturn(Inventory909Download.stream(200, null,
                null, -1, null, new ByteArrayInputStream(zip), null));

        mvc.perform(get("/inventory909/jobs/" + JOB + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"inventory909-" + JOB + ".zip\"; "
                                + "filename*=UTF-8''inventory909-" + JOB + ".zip"))
                .andExpect(content().bytes(zip));
    }

    @Test
    void downloadPassesThroughJobNotSucceeded() throws Exception
    {
        String body = "{\"error\":{\"code\":\"JOB_NOT_SUCCEEDED\",\"message\":\"任务尚未成功\","
                + "\"role\":null,\"details\":{}}}";
        when(client.open(DOWNLOAD_PATH, "1001")).thenReturn(Inventory909Download.body(409,
                "application/json", utf8(body)));

        mvc.perform(get("/inventory909/jobs/" + JOB + "/download"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_SUCCEEDED"));
    }

    @Test
    void downloadMapsUpstream5xxTo502KeepingErrorBody() throws Exception
    {
        String body = "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\",\"role\":null,"
                + "\"details\":{\"log_id\":\"abc\"}}}";
        when(client.open(DOWNLOAD_PATH, "1001")).thenReturn(Inventory909Download.body(500,
                "application/json", utf8(body)));

        mvc.perform(get("/inventory909/jobs/" + JOB + "/download"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.code").value("INTERNAL"))
                .andExpect(jsonPath("$.error.details.log_id").value("abc"));
    }

    @Test
    void downloadDeniedBeforeCallingUpstream() throws Exception
    {
        doThrow(Inventory909OwnershipException.notFound()).when(ownership).requireJobOwned(JOB);
        mvc.perform(get("/inventory909/jobs/" + JOB + "/download"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        verifyNoInteractions(client);
    }

    @Test
    void healthzForwardsUpstreamStatus() throws Exception
    {
        when(client.exchange(eq("GET"), eq("/healthz"), eq("1001"), isNull(), isNull(), isNull()))
                .thenReturn(new Inventory909Client.JsonResponse(200, "application/json",
                        utf8("{\"service\":\"c909-inventory909\",\"status\":\"ok\"}")));
        mvc.perform(get("/inventory909/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
    }

    @Test
    void unconfiguredReportsNotConfigured() throws Exception
    {
        Inventory909Properties empty = new Inventory909Properties();
        MockMvc unconfigured = MockMvcBuilders.standaloneSetup(new Inventory909Controller(
                new HttpInventory909Client(empty), ownership, empty)).build();

        unconfigured.perform(get("/inventory909/healthz"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("NOT_CONFIGURED"));
    }

    @Test
    void unreachableUpstreamReports503() throws Exception
    {
        Inventory909Properties down = new Inventory909Properties();
        down.getUpstream().setBaseUrl("http://127.0.0.1:1");
        down.getUpstream().setConnectTimeoutMs(500);
        down.getUpstream().setReadTimeoutMs(500);
        MockMvc unavailable = MockMvcBuilders.standaloneSetup(new Inventory909Controller(
                new HttpInventory909Client(down), ownership, down)).build();

        unavailable.perform(get("/inventory909/healthz"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("UPSTREAM_UNAVAILABLE"));
    }

    @Test
    void missingLoginIsUnauthorized() throws Exception
    {
        when(ownership.requireOperator()).thenThrow(Inventory909OwnershipException.unauthorized());
        mvc.perform(get("/inventory909/healthz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        verifyNoInteractions(client);
    }
}
