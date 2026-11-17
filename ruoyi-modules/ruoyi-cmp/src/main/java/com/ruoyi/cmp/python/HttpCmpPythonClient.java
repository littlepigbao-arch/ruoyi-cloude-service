package com.ruoyi.cmp.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * CmpPythonClient 的 JDK HttpURLConnection 实现（无新增依赖）
 *
 * 2xx + 合法 ParseJobView = 成功；其余抛 CmpPythonException（HTTP 状态 + Python error.code）。
 * 连接失败/超时统一抛 STATUS_TRANSPORT；响应体非法抛 STATUS_PROTOCOL。
 *
 * @author ruoyi
 */
public class HttpCmpPythonClient implements CmpPythonClient
{
    private final String baseUrl;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpCmpPythonClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs)
    {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        if (trimmed.endsWith("/"))
        {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        this.baseUrl = trimmed;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    @Override
    public PythonJobView createParseJob(String idempotencyKey, String bodyJson) throws CmpPythonException
    {
        return exchange("POST", "/internal/v1/pdf/parse-jobs", idempotencyKey, bodyJson);
    }

    @Override
    public PythonJobView getParseJob(String jobId) throws CmpPythonException
    {
        requireToken(jobId, "jobId");
        return exchange("GET", "/internal/v1/pdf/parse-jobs/" + jobId, null, null);
    }

    @Override
    public PythonJobView cancelParseJob(String jobId) throws CmpPythonException
    {
        requireToken(jobId, "jobId");
        return exchange("POST", "/internal/v1/pdf/parse-jobs/" + jobId + "/cancel", null, null);
    }

    private static void requireToken(String value, String name)
    {
        if (value == null || value.trim().isEmpty() || value.contains("/") || value.contains(".."))
        {
            throw new IllegalArgumentException("非法 " + name);
        }
    }

    private PythonJobView exchange(String method, String path, String idempotencyKey, String bodyJson)
            throws CmpPythonException
    {
        HttpURLConnection conn = null;
        try
        {
            conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoInput(true);
            if (idempotencyKey != null)
            {
                conn.setRequestProperty("Idempotency-Key", idempotencyKey);
            }
            if (bodyJson != null)
            {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] payload = bodyJson.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = conn.getOutputStream())
                {
                    out.write(payload);
                }
            }

            int status = conn.getResponseCode();
            byte[] body = readFully(status >= 400 ? conn.getErrorStream() : conn.getInputStream());

            if (status >= 200 && status < 300)
            {
                return parseView(body);
            }
            throw toException(status, body);
        }
        catch (SocketTimeoutException e)
        {
            throw new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "上游调用超时", null, e);
        }
        catch (IOException e)
        {
            throw new CmpPythonException(CmpPythonException.STATUS_TRANSPORT, null, "上游连接失败", null, e);
        }
        finally
        {
            if (conn != null)
            {
                conn.disconnect();
            }
        }
    }

    private PythonJobView parseView(byte[] body) throws CmpPythonException
    {
        try
        {
            if (body == null || body.length == 0)
            {
                throw new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "上游响应体为空", null);
            }
            PythonJobView view = mapper.readValue(body, PythonJobView.class);
            if (view.getJobId() == null || view.getState() == null)
            {
                throw new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "上游响应体缺少 jobId/state", null);
            }
            return view;
        }
        catch (CmpPythonException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            throw new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "上游响应体不合法", null, e);
        }
    }

    private CmpPythonException toException(int status, byte[] body)
    {
        String code = null;
        String message = null;
        String traceId = null;
        try
        {
            if (body != null && body.length > 0)
            {
                JsonNode root = mapper.readTree(body);
                JsonNode error = root == null ? null : root.path("error");
                if (error.isObject())
                {
                    code = error.path("code").isTextual() ? error.path("code").asText() : null;
                    message = error.path("message").isTextual() ? error.path("message").asText() : null;
                    traceId = error.path("traceId").isTextual() ? error.path("traceId").asText() : null;
                }
            }
        }
        catch (Exception ignore)
        {
            // 错误体不合法时回落为协议异常
            return new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "上游错误体不合法", null);
        }
        if (code == null)
        {
            return new CmpPythonException(CmpPythonException.STATUS_PROTOCOL, null, "上游错误体缺少 error.code", traceId);
        }
        return new CmpPythonException(status, code, message, traceId);
    }

    private static byte[] readFully(InputStream in) throws IOException
    {
        if (in == null)
        {
            return new byte[0];
        }
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1)
        {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }
}
