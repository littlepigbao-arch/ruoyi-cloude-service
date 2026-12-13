package com.ruoyi.inventory.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * C909 单机清册 P2 配置（前缀 inventory909.*）。
 *
 * 与 C919 的 inventory.* 完全分开：新增键不影响 C919 既有默认值与语义。
 * base-url 默认空 = 未配置：909 接口明确返回 NOT_CONFIGURED，C919 原接口照常工作（P2-12）。
 * 密钥只存配置/环境变量占位，浏览器永不持有。
 *
 * @author ruoyi
 */
@ConfigurationProperties(prefix = "inventory909")
public class Inventory909Properties
{
    /** 909 上游（8848 的 /api/v1/inventory909，冻结契约） */
    private final Upstream upstream = new Upstream();

    /** 上传上限（字节）；8848 侧同名上限默认 64 MiB，这里先于上游做一次边界检查 */
    private long maxUploadBytes = 64L * 1024 * 1024;

    public Upstream getUpstream()
    {
        return upstream;
    }

    public long getMaxUploadBytes()
    {
        return maxUploadBytes;
    }

    public void setMaxUploadBytes(long maxUploadBytes)
    {
        this.maxUploadBytes = maxUploadBytes;
    }

    public static class Upstream
    {
        /** 909 上游基址；空 = 未配置（接口返回 NOT_CONFIGURED，不改变 C919 行为） */
        private String baseUrl = "";

        /** 909 上游 API 前缀（契约冻结） */
        private String apiPrefix = "/api/v1/inventory909";

        /** X-API-Key（服务端保管）；空 = 不发送 */
        private String apiKey = "";

        /** 连接超时（毫秒） */
        private int connectTimeoutMs = 2000;

        /** 常规读取超时（毫秒）：上传/提交/状态 */
        private int readTimeoutMs = 30000;

        /** 下载读取超时（毫秒）：成果 ZIP 可能较大 */
        private int downloadReadTimeoutMs = 300000;

        /** 状态/上传等 JSON 响应上限（字节），防止异常响应占满内存 */
        private long maxJsonBytes = 2L * 1024 * 1024;

        public String getBaseUrl()
        {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl)
        {
            this.baseUrl = baseUrl;
        }

        public String getApiPrefix()
        {
            return apiPrefix;
        }

        public void setApiPrefix(String apiPrefix)
        {
            this.apiPrefix = apiPrefix;
        }

        public String getApiKey()
        {
            return apiKey;
        }

        public void setApiKey(String apiKey)
        {
            this.apiKey = apiKey;
        }

        public int getConnectTimeoutMs()
        {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs)
        {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs()
        {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs)
        {
            this.readTimeoutMs = readTimeoutMs;
        }

        public int getDownloadReadTimeoutMs()
        {
            return downloadReadTimeoutMs;
        }

        public void setDownloadReadTimeoutMs(int downloadReadTimeoutMs)
        {
            this.downloadReadTimeoutMs = downloadReadTimeoutMs;
        }

        public long getMaxJsonBytes()
        {
            return maxJsonBytes;
        }

        public void setMaxJsonBytes(long maxJsonBytes)
        {
            this.maxJsonBytes = maxJsonBytes;
        }
    }
}
