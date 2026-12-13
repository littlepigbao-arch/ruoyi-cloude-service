package com.ruoyi.inventory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.servlet.http.Cookie;
import com.ruoyi.inventory.client.InventoryClient;
import com.ruoyi.inventory.client.InventoryPresignedDownload;
import com.ruoyi.inventory.config.InventoryProperties;
import com.ruoyi.inventory.controller.InventoryController;
import com.ruoyi.inventory.service.InventoryOwnershipException;
import com.ruoyi.inventory.service.InventoryOwnershipService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InventoryPresignedDownloadTest
{
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private static final String JOB_PATH = "/jobs/" + ID + "/download";
    private static final String CMP_PATH = "/comparisons/" + ID + "/download";
    private static final String QUERY = "X-Amz-Credential=demo%2fabc&x=a+b&x=a%20b&X-Amz-Signature=dummy";
    private static final String DISPOSITION = "attachment; filename*=UTF-8''%E6%B8%85%E5%86%8C.xlsx";
    private static final String XLSX_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final byte[] FILE = new byte[100_000];

    private final InventoryClient client = mock(InventoryClient.class);
    private final InventoryOwnershipService ownership = mock(InventoryOwnershipService.class);
    private final AtomicInteger storageRequests = new AtomicInteger();
    private final AtomicReference<String> storageUri = new AtomicReference<>();
    private final AtomicReference<String> storageMethod = new AtomicReference<>();
    private final AtomicReference<String> storageAuthorization = new AtomicReference<>();
    private final AtomicReference<String> storageCookie = new AtomicReference<>();
    private final AtomicReference<String> storageApiKey = new AtomicReference<>();
    private HttpServer storage;
    private String origin;
    private MockMvc mvc;

    @BeforeEach
    void startStorage() throws Exception
    {
        Arrays.fill(FILE, (byte) 0xa7);
        storage = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + storage.getAddress().getPort();
        storage.createContext("/object", exchange -> {
            try
            {
                storageRequests.incrementAndGet();
                storageUri.set(exchange.getRequestURI().toString());
                storageMethod.set(exchange.getRequestMethod());
                storageAuthorization.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
                storageCookie.set(exchange.getRequestHeaders().getFirst(HttpHeaders.COOKIE));
                storageApiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                boolean zip = exchange.getRequestURI().getPath().endsWith(".zip");
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, zip ? "application/zip" : XLSX_TYPE);
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_DISPOSITION,
                        zip ? "attachment; filename=inventory.zip" : DISPOSITION);
                exchange.sendResponseHeaders(200, FILE.length);
                exchange.getResponseBody().write(FILE);
            }
            finally
            {
                exchange.close();
            }
        });
        storage.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set(HttpHeaders.LOCATION, origin + "/object/redirected.zip?" + QUERY);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        storage.createContext("/rejected", exchange -> {
            byte[] xml = "<Error><Signature>dummy</Signature></Error>".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, xml.length);
            exchange.getResponseBody().write(xml);
            exchange.close();
        });
        storage.start();
        mvc = mvc(origin);
    }

    @AfterEach
    void stopStorage()
    {
        storage.stop(0);
    }

    @Test
    void streamsXlsxWithOriginalSignedUriAndWithoutForwardingCredentials() throws Exception
    {
        String uri = "/object/%e6%b8%85%e5%86%8c.xlsx?" + QUERY;
        redirect(CMP_PATH, origin + uri);

        mvc.perform(get("/v1" + CMP_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer browser").cookie(new Cookie("session", "id"))
                        .header("X-API-Key", "incoming"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, DISPOSITION))
                .andExpect(header().string(HttpHeaders.CONTENT_LENGTH, String.valueOf(FILE.length)))
                .andExpect(content().contentType(XLSX_TYPE))
                .andExpect(content().bytes(FILE));

        verify(ownership).requireOwner(ID, InventoryOwnershipService.KIND_COMPARISON);
        assertEquals(uri, storageUri.get());
        assertEquals("GET", storageMethod.get());
        assertEquals(null, storageAuthorization.get());
        assertEquals(null, storageCookie.get());
        assertEquals(null, storageApiKey.get());
    }

    @Test
    void streamsGeneratedZip() throws Exception
    {
        redirect(JOB_PATH, origin + "/object/inventory.zip?" + QUERY);
        mvc.perform(get("/v1" + JOB_PATH))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=inventory.zip"))
                .andExpect(content().contentType("application/zip"))
                .andExpect(content().bytes(FILE));
        verify(ownership).requireOwner(ID, InventoryOwnershipService.KIND_JOB);
    }

    @Test
    void leavesDirectUpstreamResponseIntact() throws Exception
    {
        when(client.exchange("GET", JOB_PATH, null, null, null, true))
                .thenReturn(new InventoryClient.Result(200, "application/zip", "attachment; filename=demo.zip", null, FILE));
        mvc.perform(get("/v1" + JOB_PATH))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=demo.zip"))
                .andExpect(content().contentType("application/zip"))
                .andExpect(content().bytes(FILE));
        assertEquals(0, storageRequests.get());
    }

    @Test
    void rejectsUntrustedOriginUserInfoAndSecondaryRedirects() throws Exception
    {
        badGateway(JOB_PATH, origin.replace("127.0.0.1", "localhost") + "/object/report.zip?" + QUERY);
        badGateway(JOB_PATH, origin.replace("http://", "http://username@") + "/object/report.zip?" + QUERY);
        badGateway(JOB_PATH, origin.replace("http:", "https:") + "/object/report.zip?" + QUERY);
        badGateway(JOB_PATH, "http://127.0.0.1/object/report.zip?" + QUERY);
        badGateway(JOB_PATH, origin + "/redirect?" + QUERY);
        assertEquals(0, storageRequests.get());
    }

    @Test
    void wrapsStorageDenialInSanitizedBadGateway() throws Exception
    {
        badGateway(CMP_PATH, origin + "/rejected?" + QUERY);
    }

    @Test
    void deniesDownloadBeforeCallingUpstreamIfOwnershipCheckFails() throws Exception
    {
        doThrow(new InventoryOwnershipException(true, "denied"))
                .when(ownership).requireOwner(ID, InventoryOwnershipService.KIND_JOB);
        mvc.perform(get("/v1" + JOB_PATH)).andExpect(status().isForbidden());
        verifyNoInteractions(client);
    }

    @Test
    void rejectsConfiguredOriginWithAPathOrQuery()
    {
        assertThrows(IllegalArgumentException.class, () -> mvc(origin + "/bucket"));
        assertThrows(IllegalArgumentException.class, () -> mvc(origin + "?" + QUERY));
    }

    private MockMvc mvc(String allowedOrigin)
    {
        InventoryProperties properties = new InventoryProperties();
        properties.getUpstream().setDownloadOrigin(allowedOrigin);
        InventoryController controller = new InventoryController(client, ownership, new InventoryPresignedDownload(properties));
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private void redirect(String path, String location)
    {
        when(client.exchange("GET", path, null, null, null, true)).thenReturn(InventoryClient.Result.redirect(location));
    }

    private void badGateway(String path, String location) throws Exception
    {
        redirect(path, location);
        String body = mvc.perform(get("/v1" + path))
                .andExpect(status().isBadGateway())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value(502))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("dummy"));
    }
}
