package com.ruoyi.inventory.controller;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.inventory.client.Inventory909Exception;

/**
 * 909 请求/响应 JSON 字段提取（纯函数，便于单测）。
 *
 * 只提取 Java 侧做二次归属校验和错误体构造所需的字段；业务字段原样透传给 8848。
 *
 * @author ruoyi
 */
public final class Inventory909Json
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Inventory909Json()
    {
    }

    /** 从上游 JSON 响应取 job_id / file_id；缺失或非文本返回 null。 */
    public static String extractId(byte[] body, String field)
    {
        JsonNode root = parse(body);
        if (root == null)
        {
            return null;
        }
        JsonNode value = root.path(field);
        if (!value.isTextual())
        {
            return null;
        }
        String id = value.asText();
        return id == null || id.isEmpty() ? null : id;
    }

    /**
     * 从 POST /jobs 请求体取 files 的 file_id 列表（去重保序）。
     *
     * files 缺失 = 空列表（交给 8848 报 MISSING_ROLE）；files 非对象或值为非字符串 = 400 INVALID_PARAM。
     * 不接受路径/对象键/URL 作为 file_id——它们只会命中归属校验的 404（fail-closed）。
     */
    public static List<String> fileIds(byte[] body)
    {
        List<String> ids = new ArrayList<String>();
        JsonNode root = parse(body);
        if (root == null)
        {
            return ids;
        }
        JsonNode files = root.path("files");
        if (files.isMissingNode() || files.isNull())
        {
            return ids;
        }
        if (!files.isObject())
        {
            throw new Inventory909Exception(400, "INVALID_PARAM", "files 必须是 角色→file_id 的对象");
        }
        Set<String> unique = new LinkedHashSet<String>();
        Iterator<Map.Entry<String, JsonNode>> fields = files.fields();
        while (fields.hasNext())
        {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode value = entry.getValue();
            if (value == null || value.isNull())
            {
                continue;
            }
            if (!value.isTextual())
            {
                throw new Inventory909Exception(400, "INVALID_PARAM",
                        "files." + entry.getKey() + " 必须是 file_id 字符串");
            }
            String id = value.asText();
            if (id != null && !id.isEmpty())
            {
                unique.add(id);
            }
        }
        ids.addAll(unique);
        return ids;
    }

    /** 统一错误体序列化（UTF-8 字节）。 */
    public static byte[] write(Object value)
    {
        try
        {
            return MAPPER.writeValueAsBytes(value);
        }
        catch (Exception e)
        {
            throw new Inventory909Exception(500, "INTERNAL", "909 响应序列化失败", e);
        }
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
