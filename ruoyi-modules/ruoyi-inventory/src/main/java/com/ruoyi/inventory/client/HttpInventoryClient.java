package com.ruoyi.inventory.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import com.ruoyi.inventory.config.InventoryProperties;

/**
 * InventoryClient 的 JDK HttpURLConnection 实现（无新增依赖，模式同 cmp 的 HttpCmpPythonClient）。
 *
 * 关键行为：
 *   - 上游地址 = baseUrl + apiPrefix + subPath；X-API-Key 从 apiKeyEnv 指定的环境变量读取；
 *   - Idempotency-Key 原样透传（前端按参数会话生成，超时重试沿用原键）；
 *   - multipart 请求体原样字节流转发（两份 64 MiB 文件 + 头部）；
 *   - 下载请求兼容上游 302（MinIO 短时 URL，直接把 Location 交给浏览器）与 200 直传字节；
 *   - 上游错误体原样透传（FastAPI detail 字符串/数组、8848 自定义 error.message）。
 *
 * @author ruoyi
 */
public class HttpInventoryClient implements InventoryClient
{
    private final InventoryProperties props;
    private final String baseUrl;
    private final String apiPrefix;

    public HttpInventoryClient(InventoryProperties props)
    {
        this.props = props;
        String base = props.getUpstream().getBaseUrl() == null ? "" : props.getUpstream().getBaseUrl().trim();
        while (base.endsWith("/"))
        {
            base = base.substring(0, base.length() - 1);
        }
        String prefix = props.getUpstream().getApiPrefix() == null ? "" : props.getUpstream().getApiPrefix().trim();
        if (!prefix.isEmpty() && !prefix.startsWith("/"))
        {
            prefix = "/" + prefix;
        }
        while (prefix.endsWith("/"))
        {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        this.baseUrl = base;
        this.apiPrefix = prefix;
    }

    @Override
    public Result exchange(String method, String subPath, String idempotencyKey,
                           String contentType, byte[] body, boolean download) throws InventoryClientException
    {
        HttpURLConnection conn = null;
        try
        {
            conn = (HttpURLConnection) new URL(baseUrl + apiPrefix + subPath).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(props.getUpstream().getConnectTimeoutMs());
            conn.setReadTimeout(download ? props.getUpstream().getDownloadReadTimeoutMs() : props.getUpstream().getReadTimeoutMs());
            conn.setInstanceFollowRedirects(false); // 302 交给浏览器（MinIO 短时地址）
            conn.setDoInput(true);
            String apiKey = env(props.getUpstream().getApiKeyEnv());
            if (apiKey != null)
            {
                conn.setRequestProperty("X-API-Key", apiKey);
            }
            if (idempotencyKey != null && !idempotencyKey.isEmpty())
            {
                conn.setRequestProperty("Idempotency-Key", idempotencyKey);
            }
            if (body != null && body.length > 0)
            {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream())
                {
                    out.write(body);
                }
            }

            int status = conn.getResponseCode();
            if (status >= 300 && status < 400)
            {
                String location = conn.getHeaderField("Location");
                if (location == null || location.isEmpty())
                {
                    throw new InventoryClientException("UPSTREAM_REDIRECT",
                            "清册服务返回重定向但缺少 Location", null);
                }
                return Result.redirect(location);
            }
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] payload = readFully(stream, download ? Long.MAX_VALUE : props.getUpstream().getMaxJsonBytes());
            return new Result(status,
                    conn.getHeaderField("Content-Type"),
                    conn.getHeaderField("Content-Disposition"),
                    null, payload);
        }
        catch (SocketTimeoutException e)
        {
            throw new InventoryClientException("STATUS_TRANSPORT", "清册服务调用超时", e);
        }
        catch (IOException e)
        {
            throw new InventoryClientException("STATUS_TRANSPORT", "清册服务连接失败", e);
        }
        finally
        {
            if (conn != null)
            {
                conn.disconnect();
            }
        }
    }

    private static byte[] readFully(InputStream stream, long maxBytes) throws IOException
    {
        if (stream == null)
        {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        try (InputStream input = stream)
        {
            int n;
            while ((n = input.read(buffer)) != -1)
            {
                total += n;
                if (total > maxBytes)
                {
                    throw new InventoryClientException("UPSTREAM_TOO_LARGE", "清册服务响应超过上限", null);
                }
                out.write(buffer, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static String env(String name)
    {
        if (name == null || name.trim().isEmpty())
        {
            return null;
        }
        String v = System.getenv(name.trim());
        return v == null || v.isEmpty() ? null : v;
    }

}
