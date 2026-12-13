package com.ruoyi.inventory.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import com.ruoyi.inventory.config.Inventory909Properties;

/**
 * Inventory909Client 的 JDK HttpURLConnection 实现（无新增依赖，与 HttpInventoryClient 同模式）。
 *
 * 关键行为：
 *   - 地址 = base-url + api-prefix + subPath；base-url 为空时抛 NOT_CONFIGURED（不建 Bean 失败，P2-12）；
 *   - 服务端身份：X-Operator = 登录 userId，X-API-Key 从配置读；全新连接，不转发浏览器 Authorization/Cookie；
 *   - multipart 请求体原样字节透传，Idempotency-Key 原样透传；
 *   - 下载流式返回（不整体缓存 ZIP），不跟随/不转发上游 3xx；
 *   - 传输异常 → 503 UPSTREAM_UNAVAILABLE；5xx 交给 Controller 映射 502（保留上游错误体）。
 *
 * @author ruoyi
 */
public class HttpInventory909Client implements Inventory909Client
{
    private final Inventory909Properties properties;
    private final String baseUrl;
    private final String apiPrefix;

    public HttpInventory909Client(Inventory909Properties properties)
    {
        this.properties = properties;
        String base = properties.getUpstream().getBaseUrl() == null ? "" : properties.getUpstream().getBaseUrl().trim();
        while (base.endsWith("/"))
        {
            base = base.substring(0, base.length() - 1);
        }
        String prefix = properties.getUpstream().getApiPrefix() == null ? ""
                : properties.getUpstream().getApiPrefix().trim();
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
    public JsonResponse exchange(String method, String subPath, String operator, String idempotencyKey,
                                 String contentType, byte[] body) throws Inventory909Exception
    {
        HttpURLConnection conn = null;
        try
        {
            conn = openConnection(subPath, operator);
            conn.setRequestMethod(method);
            conn.setReadTimeout(properties.getUpstream().getReadTimeoutMs());
            conn.setInstanceFollowRedirects(false);
            conn.setDoInput(true);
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
                // 909 契约没有重定向形态：不接受把 Location 交给浏览器，也不跟随。
                throw new Inventory909Exception(502, "BAD_RESPONSE", "909 清册服务返回了不支持的重定向");
            }
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] payload = readFully(stream, properties.getUpstream().getMaxJsonBytes());
            return new JsonResponse(status, conn.getContentType(), payload);
        }
        catch (SocketTimeoutException e)
        {
            throw new Inventory909Exception(503, "UPSTREAM_UNAVAILABLE", "909 清册服务调用超时", e);
        }
        catch (IOException e)
        {
            throw new Inventory909Exception(503, "UPSTREAM_UNAVAILABLE", "909 清册服务连接失败", e);
        }
        finally
        {
            if (conn != null)
            {
                conn.disconnect();
            }
        }
    }

    @Override
    public Inventory909Download open(String subPath, String operator) throws Inventory909Exception
    {
        HttpURLConnection conn = null;
        boolean streaming = false;
        try
        {
            conn = openConnection(subPath, operator);
            conn.setRequestMethod("GET");
            conn.setReadTimeout(properties.getUpstream().getDownloadReadTimeoutMs());
            conn.setInstanceFollowRedirects(false);
            conn.setDoInput(true);

            int status = conn.getResponseCode();
            String contentType = conn.getContentType();
            if (status >= 300 && status < 400)
            {
                // 909 首版由服务端直接流式返回 ZIP，不应出现预签名重定向。
                throw new Inventory909Exception(502, "BAD_RESPONSE", "909 清册服务返回了不支持的下载重定向");
            }
            if (status >= 200 && status < 300)
            {
                Inventory909Download download = Inventory909Download.stream(status, contentType,
                        conn.getHeaderField("Content-Disposition"), conn.getContentLengthLong(),
                        conn.getHeaderField("X-Content-SHA256"), conn.getInputStream(), conn);
                // 连接所有权移交下载对象，流关闭后释放。
                streaming = true;
                return download;
            }
            byte[] error = readFully(conn.getErrorStream(), properties.getUpstream().getMaxJsonBytes());
            return Inventory909Download.body(status, contentType, error);
        }
        catch (SocketTimeoutException e)
        {
            throw new Inventory909Exception(503, "UPSTREAM_UNAVAILABLE", "909 清册服务下载超时", e);
        }
        catch (IOException e)
        {
            throw new Inventory909Exception(503, "UPSTREAM_UNAVAILABLE", "909 清册服务连接失败", e);
        }
        finally
        {
            if (conn != null && !streaming)
            {
                conn.disconnect();
            }
        }
    }

    private HttpURLConnection openConnection(String subPath, String operator) throws IOException
    {
        String base = baseUrl;
        if (base.isEmpty())
        {
            throw new Inventory909Exception(503, "NOT_CONFIGURED",
                    "909 清册服务未配置（inventory909.upstream.base-url），C919 功能不受影响");
        }
        if (operator == null || operator.isEmpty())
        {
            throw new Inventory909Exception(401, "UNAUTHORIZED", "缺少可信操作者（X-Operator）");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(base + apiPrefix + subPath)
                .openConnection(Proxy.NO_PROXY);
        conn.setConnectTimeout(properties.getUpstream().getConnectTimeoutMs());
        conn.setRequestProperty("X-Operator", operator);
        String apiKey = properties.getUpstream().getApiKey();
        if (apiKey != null && !apiKey.trim().isEmpty())
        {
            conn.setRequestProperty("X-API-Key", apiKey.trim());
        }
        return conn;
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
                    throw new Inventory909Exception(502, "BAD_RESPONSE", "909 清册服务响应超过上限");
                }
                out.write(buffer, 0, n);
            }
        }
        return out.toByteArray();
    }
}
