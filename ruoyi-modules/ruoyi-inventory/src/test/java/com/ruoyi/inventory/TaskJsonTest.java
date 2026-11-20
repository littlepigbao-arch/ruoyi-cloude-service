package com.ruoyi.inventory;

import com.ruoyi.inventory.controller.TaskJson;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 上游响应 / 请求体的任务 ID 提取（归属登记与参考清册校验依赖的字段）。
 */
class TaskJsonTest
{
    @Test
    void extractJobId()
    {
        byte[] body = "{\"status\":\"queued\",\"job_id\":\"11111111-2222-3333-4444-555555555555\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("11111111-2222-3333-4444-555555555555", TaskJson.extractId(body, "job_id"));
    }

    @Test
    void extractComparisonId()
    {
        byte[] body = "{\"comparison_id\":\"abc\",\"status\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("abc", TaskJson.extractId(body, "comparison_id"));
    }

    @Test
    void missingFieldReturnsNull()
    {
        byte[] body = "{\"status\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
        assertNull(TaskJson.extractId(body, "job_id"));
        assertNull(TaskJson.extractId(new byte[0], "job_id"));
        assertNull(TaskJson.extractId(null, "job_id"));
    }

    @Test
    void nonJsonReturnsNull()
    {
        assertNull(TaskJson.extractId("<html>error</html>".getBytes(StandardCharsets.UTF_8), "job_id"));
    }

    @Test
    void extractReferenceIdFromJobRequest()
    {
        byte[] body = "{\"file_no\":\"E\",\"previous_software_id\":\"8a13256b-8088-4665-b31c-e82dee301a6a\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals("8a13256b-8088-4665-b31c-e82dee301a6a", TaskJson.extractReferenceId(body));
        byte[] noRef = "{\"file_no\":\"E\"}".getBytes(StandardCharsets.UTF_8);
        assertNull(TaskJson.extractReferenceId(noRef));
    }

    @Test
    void emptyStringIdTreatedAsMissing()
    {
        byte[] body = "{\"job_id\":\"\"}".getBytes(StandardCharsets.UTF_8);
        assertNull(TaskJson.extractId(body, "job_id"));
    }
}
