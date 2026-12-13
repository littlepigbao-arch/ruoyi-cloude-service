package com.ruoyi.inventory.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 单机清册配置（前缀 inventory.*）
 *
 * 密钥不落配置：upstream.api-key-env 只写环境变量名，运行时读取真实值
 * （模式与 cmp.ai 的 tokenEnv 一致）。
 *
 * @author ruoyi
 */
@ConfigurationProperties(prefix = "inventory")
public class InventoryProperties
{
    /** 内网 8848 清册 Python 服务 */
    private final Upstream upstream = new Upstream();

    public Upstream getUpstream()
    {
        return upstream;
    }

    public static class Upstream
    {
        /** 清册服务基址（含 /api/v1/inventory 前缀之外的主机部分） */
        private String baseUrl = "http://127.0.0.1:8848";

        /** 清册服务 API 前缀（服务端固定 /api/v1/inventory） */
        private String apiPrefix = "/api/v1/inventory";

        /** X-API-Key 来源的环境变量名（不直接存密钥值；空 = 上游不要求鉴权） */
        private String apiKeyEnv = "INVENTORY_API_KEY";

        /** 连接超时（毫秒） */
        private int connectTimeoutMs = 2000;

        /** 常规读取超时（毫秒）：提交/查询 */
        private int readTimeoutMs = 30000;

        /** 下载读取超时（毫秒）：ZIP / 报告可能较大 */
        private int downloadReadTimeoutMs = 300000;

        /** MinIO 下载源（如 https://minio.example:9000），空值保留现有重定向。 */
        private String downloadOrigin = "";

        /** 上游响应体上限（字节）：状态 JSON 很小，防止异常响应占满内存 */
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

        public String getApiKeyEnv()
        {
            return apiKeyEnv;
        }

        public void setApiKeyEnv(String apiKeyEnv)
        {
            this.apiKeyEnv = apiKeyEnv;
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

        public String getDownloadOrigin()
        {
            return downloadOrigin;
        }

        public void setDownloadOrigin(String downloadOrigin)
        {
            this.downloadOrigin = downloadOrigin;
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
