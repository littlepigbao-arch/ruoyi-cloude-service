package com.ruoyi.inventory.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import javax.servlet.http.HttpServletResponse;
import com.ruoyi.inventory.config.InventoryProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** 将可信存储源的预签名文件流式传给已经通过任务归属校验的调用方。 */
@Component
public class InventoryPresignedDownload
{
    private static final String DOWNLOAD_ERROR = "清册文件暂时无法下载，请重试";
    private final InventoryProperties.Upstream settings;
    private final URI origin;

    public InventoryPresignedDownload(InventoryProperties properties)
    {
        settings = properties.getUpstream();
        String configuredOrigin = settings.getDownloadOrigin();
        origin = configuredOrigin == null || configuredOrigin.trim().isEmpty()
                ? null : parseOrigin(configuredOrigin.trim());
    }

    /** 启用时处理预签名下载。浏览器只收到文件或者脱敏后的 502。 */
    public boolean writeIfEnabled(String location, HttpServletResponse response) throws IOException
    {
        if (origin == null || location == null)
        {
            return false;
        }
        HttpURLConnection connection = null;
        try
        {
            URI target = parseWebUri(location);
            if (!origin.getScheme().equalsIgnoreCase(target.getScheme())
                    || !origin.getHost().equalsIgnoreCase(target.getHost())
                    || effectivePort(origin) != effectivePort(target))
            {
                throw new IOException(DOWNLOAD_ERROR);
            }
            // 使用签发的原始路径和查询串，新连接不读取或转发入站请求头。
            connection = (HttpURLConnection) target.toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(settings.getConnectTimeoutMs());
            connection.setReadTimeout(settings.getDownloadReadTimeoutMs());
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
            {
                throw new IOException(DOWNLOAD_ERROR);
            }
            try (InputStream input = connection.getInputStream())
            {
                writeFile(connection, input, response);
            }
        }
        catch (IOException | IllegalArgumentException e)
        {
            // URL 中含签名，异常原因和存储响应均不写入浏览器或服务日志。
            if (response.isCommitted())
            {
                throw new IOException(DOWNLOAD_ERROR);
            }
            response.reset();
            response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
            response.setContentType("application/json;charset=UTF-8");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            byte[] json = ("{\"code\":502,\"msg\":\"" + DOWNLOAD_ERROR + "\"}").getBytes(StandardCharsets.UTF_8);
            response.getOutputStream().write(json);
        }
        finally
        {
            if (connection != null)
            {
                connection.disconnect();
            }
        }
        return true;
    }

    private static void writeFile(HttpURLConnection connection, InputStream input, HttpServletResponse response)
            throws IOException
    {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        String contentType = connection.getContentType();
        response.setContentType(contentType == null ? "application/octet-stream" : contentType);
        String disposition = connection.getHeaderField(HttpHeaders.CONTENT_DISPOSITION);
        if (disposition != null)
        {
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition);
        }
        long size = connection.getContentLengthLong();
        if (size >= 0)
        {
            response.setContentLengthLong(size);
        }
        OutputStream output = response.getOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1)
        {
            output.write(buffer, 0, read);
        }
    }

    private static URI parseOrigin(String value)
    {
        URI uri = parseWebUri(value);
        if (!(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())) || uri.getRawQuery() != null)
        {
            throw new IllegalArgumentException("inventory.upstream.download-origin 须为 HTTP(S) 源地址");
        }
        return uri;
    }

    private static URI parseWebUri(String value)
    {
        try
        {
            URI uri = new URI(value);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535)
            {
                return uri;
            }
        }
        catch (URISyntaxException ignored)
        {
            // 无效 URI 可能包含签名，异常不能附带原值。
        }
        throw new IllegalArgumentException("清册下载源地址无效");
    }

    private static int effectivePort(URI uri)
    {
        return uri.getPort() != -1 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }
}
