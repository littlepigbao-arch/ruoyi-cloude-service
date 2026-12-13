package com.ruoyi.inventory;

import java.nio.charset.StandardCharsets;
import com.ruoyi.inventory.client.Inventory909Client;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 909 归属校验（Java 侧二次校验）：上传登记 file owner、提交登记 job owner，
 * 跨用户状态/下载/文件引用一律 404；无登录态 401；身份仍来自网关注入的用户头。
 */
@SpringBootTest
public class Inventory909OwnershipIntegrationTest
{
    private static final String FILE = "f_11111111111111111111111111111111";
    private static final String JOB = "j_22222222222222222222222222222222";
    private static final String UPLOAD_BODY = "--b\r\nContent-Disposition: form-data; name=\"role\"\r\n\r\n"
            + "cpc_sspl\r\n--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.xlsx\"\r\n"
            + "Content-Type: application/octet-stream\r\n\r\nDATA\r\n--b--\r\n";

    @Autowired
    private WebApplicationContext context;

    @MockBean
    private Inventory909Client client;

    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception
    {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        when(client.exchange(eq("POST"), eq("/uploads"), anyString(), isNull(), any(), any()))
                .thenReturn(new Inventory909Client.JsonResponse(201, "application/json",
                        utf8("{\"file_id\":\"" + FILE + "\",\"role\":\"cpc_sspl\","
                                + "\"name\":\"cpc_sspl.xlsx\",\"bytes\":4,\"sha256\":\"s\"}")));
        when(client.exchange(eq("POST"), eq("/jobs"), anyString(), any(), any(), any()))
                .thenReturn(new Inventory909Client.JsonResponse(202, "application/json",
                        utf8("{\"job_id\":\"" + JOB + "\",\"status\":\"queued\",\"replayed\":false}")));
        when(client.exchange(eq("GET"), eq("/jobs/" + JOB), anyString(), isNull(), isNull(), isNull()))
                .thenReturn(new Inventory909Client.JsonResponse(200, "application/json",
                        utf8("{\"job_id\":\"" + JOB + "\",\"status\":\"succeeded\",\"downloadable\":true}")));
    }

    private static byte[] utf8(String text)
    {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String submitBody()
    {
        return "{\"outputs\":[\"sspl\"],\"sspl_groups\":[\"cpc\"],\"package_kind\":\"partial\","
                + "\"params\":{\"file_no\":\"973HZ2278\",\"version\":\"B\",\"msn\":\"10216\"},"
                + "\"files\":{\"cpc_sspl\":\"" + FILE + "\"}}";
    }

    private static MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder builder,
                                                        String userId, String userName)
    {
        return builder
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, userId)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, userName);
    }

    private void uploadAsA() throws Exception
    {
        mvc.perform(asUser(post("/inventory909/uploads"), "1001", "userA")
                        .contentType("multipart/form-data; boundary=b")
                        .content(utf8(UPLOAD_BODY)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.file_id").value(FILE));
    }

    private void submitAsA() throws Exception
    {
        mvc.perform(asUser(post("/inventory909/jobs"), "1001", "userA")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-1")
                        .content(utf8(submitBody())))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.job_id").value(JOB));
    }

    @Test
    void ownerCanUploadSubmitAndReadStatus() throws Exception
    {
        uploadAsA();
        submitAsA();
        mvc.perform(asUser(get("/inventory909/jobs/" + JOB), "1001", "userA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("succeeded"));
    }

    @Test
    void otherUserGetsNotFoundOnStatusAndDownload() throws Exception
    {
        uploadAsA();
        submitAsA();
        mvc.perform(asUser(get("/inventory909/jobs/" + JOB), "1002", "userB"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(asUser(get("/inventory909/jobs/" + JOB + "/download"), "1002", "userB"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void otherUserCannotReuseUploadedFile() throws Exception
    {
        uploadAsA();
        mvc.perform(asUser(post("/inventory909/jobs"), "1002", "userB")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-b")
                        .content(utf8(submitBody())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        verify(client, never()).exchange(eq("POST"), eq("/jobs"), anyString(), any(), any(), any());
    }

    @Test
    void unknownJobIsNotFoundEvenForLoggedInUser() throws Exception
    {
        mvc.perform(asUser(get("/inventory909/jobs/j_33333333333333333333333333333333"), "1001", "userA"))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingIdentityIsUnauthorized() throws Exception
    {
        mvc.perform(get("/inventory909/jobs/" + JOB))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void malformedFilesIsInvalidParamBeforeUpstream() throws Exception
    {
        mvc.perform(asUser(post("/inventory909/jobs"), "1001", "userA")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "key-bad")
                        .content(utf8("{\"files\":[]}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_PARAM"));
        verify(client, never()).exchange(eq("POST"), eq("/jobs"), anyString(), any(), any(), any());
    }

    @Test
    void ownerRetryWithSameKeyKeepsOriginalOwnership() throws Exception
    {
        uploadAsA();
        submitAsA();
        submitAsA();
        mvc.perform(asUser(get("/inventory909/jobs/" + JOB), "1001", "userA"))
                .andExpect(status().isOk());
    }
}
