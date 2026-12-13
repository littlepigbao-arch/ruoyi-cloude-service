package com.ruoyi.inventory;

import java.nio.charset.StandardCharsets;
import com.ruoyi.inventory.client.InventoryClient;
import com.ruoyi.inventory.controller.Inventory909Controller;
import com.ruoyi.inventory.controller.InventoryController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P2-12：909 未配置时明确返回 NOT_CONFIGURED，且 C919 原有路由与 Bean 装配不受影响。
 */
@SpringBootTest
public class Inventory909NotConfiguredTest
{
    @Autowired
    private WebApplicationContext context;

    /** C919 上游替身：只用于证明 909 未配置不影响 C919 路由。 */
    @MockBean
    private InventoryClient c919Client;

    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception
    {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        when(c919Client.exchange(eq("GET"), eq("/healthz"), isNull(), isNull(), isNull(), eq(false)))
                .thenReturn(new InventoryClient.Result(200, "application/json", null, null,
                        "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
    }

    private static MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder builder,
                                                        String userId, String userName)
    {
        return builder
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USER_ID, userId)
                .header(com.ruoyi.common.core.constant.SecurityConstants.DETAILS_USERNAME, userName);
    }

    @Test
    void c919RoutesAndBeansSurviveMissing909Config() throws Exception
    {
        // C919 原接口照常工作
        mvc.perform(get("/v1/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        // 909 明确报未配置，而不是连接一个不存在的上游
        mvc.perform(asUser(get("/inventory909/healthz"), "1001", "userA"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.error.message", containsString("未配置")));
        // 两个 Controller 均已装配（909 配置缺失不阻断上下文）
        assertNotNull(context.getBean(InventoryController.class));
        assertNotNull(context.getBean(Inventory909Controller.class));
    }

    @Test
    void nineZeroNineUploadAlsoReportsNotConfigured() throws Exception
    {
        mvc.perform(asUser(post("/inventory909/uploads"), "1001", "userA")
                        .contentType("multipart/form-data; boundary=b")
                        .content("--b--\r\n".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("NOT_CONFIGURED"));
    }
}
