package com.ruoyi.cmp.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 规范 JSON：键排序、UTF-8、无空白；语义相同对象逐字一致（与 Python canonical_json 对齐）
 *
 * @author ruoyi
 */
public final class CanonicalJson
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CanonicalJson()
    {
    }

    public static String canonical(JsonNode node)
    {
        StringBuilder sb = new StringBuilder();
        write(node, sb);
        return sb.toString();
    }

    public static String canonical(Object pojo)
    {
        return canonical(MAPPER.valueToTree(pojo));
    }

    public static String canonicalJsonSha256(JsonNode node)
    {
        return CmpIds.sha256Hex(canonical(node).getBytes(StandardCharsets.UTF_8));
    }

    public static JsonNode parseObject(String json) throws IOException
    {
        return MAPPER.readTree(json);
    }

    public static ObjectMapper mapper()
    {
        return MAPPER;
    }

    private static void write(JsonNode node, StringBuilder sb)
    {
        if (node == null || node.isNull() || node.isMissingNode())
        {
            sb.append("null");
            return;
        }
        if (node.isObject())
        {
            ObjectNode obj = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            obj.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            sb.append('{');
            boolean first = true;
            for (String name : names)
            {
                if (!first)
                {
                    sb.append(',');
                }
                first = false;
                writeString(name, sb);
                sb.append(':');
                write(obj.get(name), sb);
            }
            sb.append('}');
            return;
        }
        if (node.isArray())
        {
            sb.append('[');
            boolean first = true;
            for (JsonNode child : node)
            {
                if (!first)
                {
                    sb.append(',');
                }
                first = false;
                write(child, sb);
            }
            sb.append(']');
            return;
        }
        if (node.isTextual())
        {
            writeString(node.asText(), sb);
            return;
        }
        if (node.isNumber())
        {
            sb.append(node.asText());
            return;
        }
        if (node.isBoolean())
        {
            sb.append(node.asBoolean() ? "true" : "false");
            return;
        }
        // 兜底：按原始文本输出
        writeString(node.asText(), sb);
    }

    private static void writeString(String s, StringBuilder sb)
    {
        sb.append('"');
        for (int i = 0; i < s.length(); i++)
        {
            char c = s.charAt(i);
            switch (c)
            {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                default:
                    if (c < 0x20)
                    {
                        sb.append(String.format("\\u%04x", (int) c));
                    }
                    else
                    {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    /** 便捷：从 Map 构建 ObjectNode */
    public static ObjectNode obj()
    {
        return MAPPER.createObjectNode();
    }

    public static ObjectNode obj(Map<String, ?> map)
    {
        return MAPPER.valueToTree(map);
    }
}
