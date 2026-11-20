package com.ruoyi.cmp.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * CmpAiClient 的 JDK HttpURLConnection 实现（无新增依赖）。
 *
 * 2xx + 合法 JSON 对象 = 交给上层校验；连接失败/超时抛 AI_FILL_TRANSPORT；
 * 非 JSON、非对象或超过 maxResponseBytes 抛 AI_FILL_PROTOCOL。
 *
 * 日志与异常不含标题原文与响应内容（AF06 数据边界）。
 *
 * @author ruoyi
 */
public class HttpCmpAiClient implements CmpAiClient
{
    private final String baseUrl;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxResponseBytes;
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpCmpAiClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs, int maxResponseBytes)
    {
        this(baseUrl, connectTimeoutMs, readTimeoutMs, maxResponseBytes, 0);
    }

    public HttpCmpAiClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs,
                           int maxResponseBytes, int maxRequestBytes)
    {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        if (trimmed.endsWith("/"))
        {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        this.baseUrl = trimmed;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRequestBytes = maxRequestBytes > 0 ? maxRequestBytes : Integer.MAX_VALUE;
    }

    private final int maxRequestBytes;

    @Override
    public ObjectNode call(ObjectNode wireRequest) throws CmpAiException
    {
        if (baseUrl.isEmpty())
        {
            throw CmpAiException.notConfigured("AI 匹配地址未配置（cmp.ai.base-url）");
        }
        byte[] payload = wireRequest.toString().getBytes(StandardCharsets.UTF_8);
        if (payload.length > maxRequestBytes)
        {
            throw CmpAiException.protocol("AI 请求体超过上限（" + maxRequestBytes + "B），未发送");
        }
        HttpURLConnection conn;
        try
        {
            conn = (HttpURLConnection) new URL(baseUrl + "/internal/v1/cmp/title-mappings")
                    .openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setFixedLengthStreamingMode(payload.length);
        }
        catch (Exception e)
        {
            throw CmpAiException.transport("AI 匹配端点连接建立失败");
        }
        try (OutputStream out = conn.getOutputStream())
        {
            out.write(payload);
        }
        catch (SocketTimeoutException e)
        {
            throw CmpAiException.transport("AI 匹配请求写入超时");
        }
        catch (Exception e)
        {
            throw CmpAiException.transport("AI 匹配请求发送失败");
        }
        int status;
        byte[] body;
        try
        {
            status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            body = readBounded(in);
        }
        catch (SocketTimeoutException e)
        {
            throw CmpAiException.transport("AI 匹配响应读取超时");
        }
        catch (CmpAiException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            throw CmpAiException.transport("AI 匹配响应读取失败");
        }
        if (status < 200 || status >= 300)
        {
            throw CmpAiException.protocol("AI 匹配端点返回非 2xx（HTTP " + status + "）");
        }
        JsonNode parsed;
        try
        {
            parsed = mapper.readTree(body);
        }
        catch (Exception e)
        {
            throw CmpAiException.protocol("AI 匹配响应非合法 JSON");
        }
        if (parsed == null || !parsed.isObject())
        {
            throw CmpAiException.protocol("AI 匹配响应须为 JSON 对象");
        }
        return (ObjectNode) parsed;
    }

    /** 有界读取：超过 maxResponseBytes 即拒绝（不等读完整响应）。 */
    private byte[] readBounded(InputStream in) throws Exception
    {
        if (in == null)
        {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1)
        {
            total += n;
            if (total > maxResponseBytes)
            {
                throw CmpAiException.protocol("AI 匹配响应超过大小上限（" + maxResponseBytes + "B）");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
