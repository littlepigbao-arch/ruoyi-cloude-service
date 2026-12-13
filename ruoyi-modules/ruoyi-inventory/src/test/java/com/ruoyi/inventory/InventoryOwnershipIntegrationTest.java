package com.ruoyi.inventory;

import java.nio.charset.StandardCharsets;
import com.ruoyi.inventory.client.InventoryClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务归属校验（FE07 的服务端部分）：提交登记 owner，他人查询/下载 403，本人放行。
 *
 * 身份来源与生产一致——网关注入的请求头（SecurityConstants.DETAILS_USER_ID / DETAILS_USERNAME），
 * 经 HeaderInterceptor 写入 SecurityContextHolder；测试直接设置同名头模拟两个账号。
 * 上游 8848 用替身（固定 202 + job_id），不依赖真实服务与密钥；归属表用 H2 内存库（MySQL 模式）。
 */
@SpringBootTest(properties = "inventory.upstream.download-origin=")
public class InventoryOwnershipIntegrationTest
{
    private static final String JOB_ID = "11111111-2222-3333-4444-555555555555";
    private static final String OTHER_JOB_ID = "22222222-3333-4444-5555-666666666666";
    private static final String CMP_ID = "33333333-4444-5555-6666-777777777777";
    /** 模拟 MinIO 短时下载地址（上游 302 的 Location）。 */
    private static final String REDIRECT_URL = "http://minio.local:9000/c919-inventory/report.xlsx?X-Amz-Signature=demo";

    @Autowired
    private WebApplicationContext context;

    /** 上游替身：提交固定成功，任务 ID 按上游契约取幂等键（canonical_id(idempotency_key)）。 */
    @MockBean
    private InventoryClient client;

    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception
    {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("POST"),
                org.mockito.ArgumentMatchers.eq("/jobs"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(invocation -> new InventoryClient.Result(202, "application/json", null, null,
                        ("{\"status\":\"queued\",\"job_id\":\""
                                + (String) invocation.getArgument(2) + "\"}").getBytes()));
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("GET"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(invocation -> new InventoryClient.Result(200, "application/json", null, null,
                        ("{\"status\":\"succeeded\",\"job_id\":\"" + JOB_ID + "\"}").getBytes()));
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("POST"),
                org.mockito.ArgumentMatchers.eq("/comparisons"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(invocation -> new InventoryClient.Result(202, "application/json", null, null,
                        ("{\"status\":\"queued\",\"comparison_id\":\""
                                + (String) invocation.getArgument(2) + "\"}").getBytes()));
    }

    /** 以指定账号身份发请求（与生产一致：网关注入 user_id / 用户名头）。 */
    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder asUser(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder,
            String userId, String userName)
    {
        return builder
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, userId)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, userName);
    }

    private void submitComparisonAsUserA() throws Exception
    {
        mvc.perform(asUser(post("/v1/comparisons"), "1001", "userA")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .header("Idempotency-Key", CMP_ID)
                .content(new byte[0]))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.comparison_id").value(CMP_ID));
    }

    private void submitAsUserA() throws Exception
    {
        mvc.perform(post("/v1/jobs")
                .contentType(MediaType.APPLICATION_JSON)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1001")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userA")
                .header("Idempotency-Key", JOB_ID)
                .content("{\"file_no\":\"E-C971JB118\",\"version\":\"A\",\"msn\":\"MSN00060\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job_id").value(JOB_ID));
    }

    @Test
    void submitRecordsOwnerAndOwnerCanRead() throws Exception
    {
        submitAsUserA();
        // 本人查询放行
        mvc.perform(get("/v1/jobs/" + JOB_ID)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1001")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("succeeded"));
    }

    @Test
    void otherUserGetsForbiddenOnStatusAndDownload() throws Exception
    {
        submitAsUserA();
        // 他人查询 403，且不触达上游（消息可读）
        mvc.perform(get("/v1/jobs/" + JOB_ID)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1002")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userB"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.msg").value("无权访问他人的清册任务"));
        // 他人下载同样 403
        mvc.perform(get("/v1/jobs/" + JOB_ID + "/download")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1002")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userB"))
                .andExpect(status().isForbidden());
        // 他人继续 403
        mvc.perform(post("/v1/jobs/" + JOB_ID + "/continue")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1002")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userB"))
                .andExpect(status().isForbidden());
    }

    @Test
    void superAdminCanAccessAnyTask() throws Exception
    {
        submitAsUserA();
        mvc.perform(get("/v1/jobs/" + JOB_ID)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "admin"))
                .andExpect(status().isOk());
    }

    @Test
    void unknownTaskDeniedEvenForOwner() throws Exception
    {
        // 无归属记录的任务：fail-closed，本人也 403（启用归属校验前的历史任务不开放）
        mvc.perform(get("/v1/jobs/" + OTHER_JOB_ID)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, "1001")
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, "userA"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.msg").value("无权访问该清册任务"));
    }

    @Test
    void missingIdentityIsDenied() throws Exception
    {
        submitAsUserA();
        // 不带身份头（网关必然注入；缺失按拒绝处理）
        mvc.perform(get("/v1/jobs/" + JOB_ID))
                .andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------ 补充：重复提交的归属核对

    @Test
    void ownerRetryWithSameKeySucceeds() throws Exception
    {
        submitAsUserA();
        // 本人沿用同一幂等键重试：仍返回原任务（202），不被归属校验拦截
        mvc.perform(asUser(post("/v1/jobs"), "1001", "userA")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", JOB_ID)
                .content("{\"file_no\":\"E-C971JB118\",\"version\":\"A\",\"msn\":\"MSN00060\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job_id").value(JOB_ID));
    }

    @Test
    void submitWithKeyOwnedByOtherUserIsForbidden() throws Exception
    {
        submitAsUserA();
        // 他人用同一幂等键提交：上游会返回 A 的任务，服务端必须拦下（403），不把上游响应转发给 B
        mvc.perform(asUser(post("/v1/jobs"), "1002", "userB")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", JOB_ID)
                .content("{\"file_no\":\"E-C971JB118\",\"version\":\"A\",\"msn\":\"MSN00060\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    // ------------------------------------------------------------ 补充：MinIO 302 下载

    @Test
    void jobDownloadRedirectPreservesLocation() throws Exception
    {
        submitAsUserA();
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("GET"),
                org.mockito.ArgumentMatchers.eq("/jobs/" + JOB_ID + "/download"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(InventoryClient.Result.redirect(REDIRECT_URL));
        mvc.perform(asUser(get("/v1/jobs/" + JOB_ID + "/download"), "1001", "userA"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", REDIRECT_URL));
    }

    @Test
    void comparisonDownloadWithoutTrustedOriginDoesNotRedirectBrowser() throws Exception
    {
        submitComparisonAsUserA();
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("GET"),
                org.mockito.ArgumentMatchers.eq("/comparisons/" + CMP_ID + "/download"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(InventoryClient.Result.redirect(REDIRECT_URL));
        mvc.perform(asUser(get("/v1/comparisons/" + CMP_ID + "/download"), "1001", "userA"))
                .andExpect(status().isBadGateway())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.code").value(502));
    }

    @Test
    void comparisonDownloadPreservesDirectFileAndUpstreamError() throws Exception
    {
        submitComparisonAsUserA();
        String path = "/comparisons/" + CMP_ID + "/download";
        byte[] report = {1, 2, 3};
        org.mockito.Mockito.when(client.exchange("GET", path, null, null, null, true))
                .thenReturn(new InventoryClient.Result(200, "application/octet-stream",
                        "attachment; filename=report.xlsx", null, report))
                .thenReturn(new InventoryClient.Result(409, "application/json", null, null,
                        "{\"detail\":\"not ready\"}".getBytes(StandardCharsets.UTF_8)));

        mvc.perform(asUser(get("/v1" + path), "1001", "userA"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=report.xlsx"))
                .andExpect(content().bytes(report));
        mvc.perform(asUser(get("/v1" + path), "1001", "userA"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("not ready"));
    }

    @Test
    void comparisonSubmitAndStatusDoNotForwardUnexpectedRedirects() throws Exception
    {
        submitComparisonAsUserA();
        org.mockito.Mockito.when(client.exchange("GET", "/comparisons/" + CMP_ID, null, null, null, false))
                .thenReturn(InventoryClient.Result.redirect(REDIRECT_URL));
        org.mockito.Mockito.when(client.exchange(
                org.mockito.ArgumentMatchers.eq("POST"),
                org.mockito.ArgumentMatchers.eq("/comparisons"),
                org.mockito.ArgumentMatchers.eq(OTHER_JOB_ID),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(byte[].class),
                org.mockito.ArgumentMatchers.eq(false)))
                .thenReturn(InventoryClient.Result.redirect(REDIRECT_URL));

        mvc.perform(asUser(get("/v1/comparisons/" + CMP_ID), "1001", "userA"))
                .andExpect(status().isBadGateway())
                .andExpect(header().doesNotExist("Location"));
        mvc.perform(asUser(post("/v1/comparisons"), "1001", "userA")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .header("Idempotency-Key", OTHER_JOB_ID))
                .andExpect(status().isBadGateway())
                .andExpect(header().doesNotExist("Location"));
    }

    // ------------------------------------------------------------ 补充：同键跨种类（job / comparison 各自独立归属）

    @Test
    void sameKeyAcrossKindsIsIndependent() throws Exception
    {
        // 同一账号把同一个幂等键先后用于生成与比对（8848 以幂等键作任务 ID：
        // job_id 与 comparison_id 相同）——两类任务的归属必须互不覆盖
        submitAsUserA();
        mvc.perform(asUser(post("/v1/comparisons"), "1001", "userA")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .header("Idempotency-Key", JOB_ID)
                .content(new byte[0]))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.comparison_id").value(JOB_ID));
        // 修复前：comparison 查询命中 job 的归属记录，种类不匹配 403
        mvc.perform(asUser(get("/v1/comparisons/" + JOB_ID), "1001", "userA"))
                .andExpect(status().isOk());
        mvc.perform(asUser(get("/v1/jobs/" + JOB_ID), "1001", "userA"))
                .andExpect(status().isOk());
    }
}
