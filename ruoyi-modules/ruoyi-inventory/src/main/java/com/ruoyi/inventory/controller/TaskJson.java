package com.ruoyi.inventory.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 上游响应 / 请求体的字段提取（纯函数，便于单测）。
 *
 * @author ruoyi
 */
public final class TaskJson
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TaskJson()
    {
    }

    /** 从上游 JSON 响应取任务 ID（job_id / comparison_id / file_id）；缺失返回 null。 */
    public static String extractId(byte[] body, String field)
    {
        JsonNode node = parse(body);
        if (node == null)
        {
            return null;
        }
        JsonNode value = node.path(field);
        String id = value.isTextual() ? value.asText() : null;
        return id == null || id.isEmpty() ? null : id;
    }

    /** 从生成请求 JSON 取 previous_software_id；缺失返回 null。 */
    public static String extractReferenceId(byte[] body)
    {
        return extractId(body, "previous_software_id");
    }

    private static JsonNode parse(byte[] body)
    {
        if (body == null || body.length == 0)
        {
            return null;
        }
        try
        {
            return MAPPER.readTree(body);
        }
        catch (Exception e)
        {
            return null;
        }
    }
}
