package com.ruoyi.inventory;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import com.ruoyi.inventory.client.Inventory909Exception;
import com.ruoyi.inventory.controller.Inventory909Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 909 请求体提取：file_id 列表（二次归属校验用）与响应 id 提取。
 */
class Inventory909JsonTest
{
    private static byte[] utf8(String text)
    {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void fileIdsKeepOrderAndDeduplicate()
    {
        String json = "{\"files\":{\"cpc_sspl\":\"f_1\",\"cpc_conversion\":\"f_2\",\"cpc_option\":\"f_1\"}}";
        assertEquals(Arrays.asList("f_1", "f_2"), Inventory909Json.fileIds(utf8(json)));
    }

    @Test
    void missingFilesIsEmptyList()
    {
        assertTrue(Inventory909Json.fileIds(utf8("{\"outputs\":[\"sspl\"]}")).isEmpty());
        assertTrue(Inventory909Json.fileIds(new byte[0]).isEmpty());
        assertTrue(Inventory909Json.fileIds(null).isEmpty());
    }

    @Test
    void nullFileValueIsSkipped()
    {
        String json = "{\"files\":{\"cpc_sspl\":null,\"cpc_option\":\"f_3\"}}";
        assertEquals(Collections.singletonList("f_3"), Inventory909Json.fileIds(utf8(json)));
    }

    @Test
    void nonObjectFilesIsInvalidParam()
    {
        Inventory909Exception error = assertThrows(Inventory909Exception.class,
                () -> Inventory909Json.fileIds(utf8("{\"files\":[]}")));
        assertEquals(400, error.getStatus());
        assertEquals("INVALID_PARAM", error.getCode());
    }

    @Test
    void nonTextualFileIdIsInvalidParam()
    {
        Inventory909Exception error = assertThrows(Inventory909Exception.class,
                () -> Inventory909Json.fileIds(utf8("{\"files\":{\"cpc_sspl\":123}}")));
        assertEquals(400, error.getStatus());
        assertEquals("INVALID_PARAM", error.getCode());
    }

    @Test
    void invalidJsonDoesNotThrowForFileIds()
    {
        assertTrue(Inventory909Json.fileIds(utf8("<html>bad gateway</html>")).isEmpty());
    }

    @Test
    void extractIds()
    {
        assertEquals("j_1", Inventory909Json.extractId(utf8("{\"job_id\":\"j_1\"}"), "job_id"));
        assertEquals("f_1", Inventory909Json.extractId(utf8("{\"file_id\":\"f_1\"}"), "file_id"));
    }

    @Test
    void extractIdMissingOrNonTextualReturnsNull()
    {
        assertNull(Inventory909Json.extractId(utf8("{\"status\":\"queued\"}"), "job_id"));
        assertNull(Inventory909Json.extractId(utf8("{\"job_id\":\"\"}"), "job_id"));
        assertNull(Inventory909Json.extractId(utf8("{\"job_id\":42}"), "job_id"));
        assertNull(Inventory909Json.extractId(null, "job_id"));
        assertNull(Inventory909Json.extractId(utf8("not json"), "job_id"));
    }
}
