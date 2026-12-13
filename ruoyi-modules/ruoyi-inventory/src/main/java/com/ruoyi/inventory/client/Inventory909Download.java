package com.ruoyi.inventory.client;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;

/**
 * 909 下载结果：2xx 时持有上游输入流（由 Controller 流式写给浏览器），
 * 非 2xx 时持有较小的 JSON 错误体（不把 ZIP 塞进 JSON，也不整体缓存 ZIP）。
 *
 * @author ruoyi
 */
public final class Inventory909Download implements Closeable
{
    private final int status;
    private final String contentType;
    private final String contentDisposition;
    private final long contentLength;
    private final String contentSha256;
    private final InputStream stream;
    private final byte[] errorBody;
    private final HttpURLConnection connection;

    private Inventory909Download(int status, String contentType, String contentDisposition, long contentLength,
                                 String contentSha256, InputStream stream, byte[] errorBody,
                                 HttpURLConnection connection)
    {
        this.status = status;
        this.contentType = contentType;
        this.contentDisposition = contentDisposition;
        this.contentLength = contentLength;
        this.contentSha256 = contentSha256;
        this.stream = stream;
        this.errorBody = errorBody;
        this.connection = connection;
    }

    /** 上游返回非 2xx：只有错误 JSON。 */
    public static Inventory909Download body(int status, String contentType, byte[] errorBody)
    {
        return new Inventory909Download(status, contentType, null, -1, null, null,
                errorBody == null ? new byte[0] : errorBody, null);
    }

    /** 上游 2xx 且需要流式转发。 */
    public static Inventory909Download stream(int status, String contentType, String contentDisposition,
                                              long contentLength, String contentSha256, InputStream stream,
                                              HttpURLConnection connection)
    {
        return new Inventory909Download(status, contentType, contentDisposition, contentLength, contentSha256,
                stream, null, connection);
    }

    public boolean isSuccess()
    {
        return status >= 200 && status < 300;
    }

    public int getStatus()
    {
        return status;
    }

    public String getContentType()
    {
        return contentType;
    }

    public String getContentDisposition()
    {
        return contentDisposition;
    }

    public long getContentLength()
    {
        return contentLength;
    }

    public String getContentSha256()
    {
        return contentSha256;
    }

    public InputStream getStream()
    {
        return stream;
    }

    public byte[] getErrorBody()
    {
        return errorBody;
    }

    @Override
    public void close()
    {
        if (stream != null)
        {
            try
            {
                stream.close();
            }
            catch (IOException ignored)
            {
                // 关闭失败不影响已写出的响应。
            }
        }
        if (connection != null)
        {
            connection.disconnect();
        }
    }
}
