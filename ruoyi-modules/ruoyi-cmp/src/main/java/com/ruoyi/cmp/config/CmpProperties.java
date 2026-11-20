package com.ruoyi.cmp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * CMP 配置（前缀 cmp.*）
 *
 * 无任何口令：桶凭据只以环境变量“名”注入（accessKeyEnv/secretKeyEnv）。
 *
 * @author ruoyi
 */
@ConfigurationProperties(prefix = "cmp")
public class CmpProperties
{
    /** Python 内部接口 */
    private final Python python = new Python();

    /** 桶名（服务端配置，前端不可传） */
    private final Buckets buckets = new Buckets();

    /** 对象存储后端 */
    private final Storage storage = new Storage();

    /** 上传限制 */
    private final Upload upload = new Upload();

    /** 结果核验有界读取 */
    private final Result result = new Result();

    /** AI 填充（TASK-CMP-AI-FILL-05）：标题专用匹配端点，未配置时保留人工入口 */
    private final Ai ai = new Ai();

    public Python getPython()
    {
        return python;
    }

    public Buckets getBuckets()
    {
        return buckets;
    }

    public Storage getStorage()
    {
        return storage;
    }

    public Upload getUpload()
    {
        return upload;
    }

    public Result getResult()
    {
        return result;
    }

    public Ai getAi()
    {
        return ai;
    }

    public static class Python
    {
        /** 基址，如 http://127.0.0.1:8100 */
        private String baseUrl = "http://127.0.0.1:8100";

        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 10000;

        /**
         * **轻量状态查询**专用时限（TASK-CMP-READ-PERFORMANCE-04 §5.1）。
         * 必须短于前端 CMP 实例的 10 秒轻量查询上限，并留出数据库与返回开销。
         * 只作用于 {@code view=status} 的 Python 回源；创建/取消/完整读取仍用上面两项。
         */
        private int statusConnectTimeoutMs = 1000;
        private int statusReadTimeoutMs = 3000;

        public String getBaseUrl()
        {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl)
        {
            this.baseUrl = baseUrl;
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

        public int getStatusConnectTimeoutMs()
        {
            return statusConnectTimeoutMs;
        }

        public void setStatusConnectTimeoutMs(int statusConnectTimeoutMs)
        {
            this.statusConnectTimeoutMs = statusConnectTimeoutMs;
        }

        public int getStatusReadTimeoutMs()
        {
            return statusReadTimeoutMs;
        }

        public void setStatusReadTimeoutMs(int statusReadTimeoutMs)
        {
            this.statusReadTimeoutMs = statusReadTimeoutMs;
        }
    }

    public static class Buckets
    {
        private String source = "cmp-source";
        private String structure = "cmp-structured";
        private String assets = "cmp-assets";

        public String getSource()
        {
            return source;
        }

        public void setSource(String source)
        {
            this.source = source;
        }

        public String getStructure()
        {
            return structure;
        }

        public void setStructure(String structure)
        {
            this.structure = structure;
        }

        public String getAssets()
        {
            return assets;
        }

        public void setAssets(String assets)
        {
            this.assets = assets;
        }
    }

    public static class Storage
    {
        /** local | minio（默认 local 便于开发；生产经 Nacos 配置覆盖） */
        private String backend = "local";

        private final Local local = new Local();
        private final Minio minio = new Minio();

        public String getBackend()
        {
            return backend;
        }

        public void setBackend(String backend)
        {
            this.backend = backend;
        }

        public Local getLocal()
        {
            return local;
        }

        public Minio getMinio()
        {
            return minio;
        }

        public static class Local
        {
            /** 本地根目录（开发回环用） */
            private String root = "G:/temp/cmp-mvp/storage";

            public String getRoot()
            {
                return root;
            }

            public void setRoot(String root)
            {
                this.root = root;
            }
        }

        public static class Minio
        {
            /** 端点，环境变量注入名 CMP_MINIO_ENDPOINT */
            private String endpoint = "${CMP_MINIO_ENDPOINT:}";

            private boolean secure = false;

            /** 凭据环境变量名（不保存口令值） */
            private String accessKeyEnv = "CMP_MINIO_AK";
            private String secretKeyEnv = "CMP_MINIO_SK";

            /**
             * 凭据明文（可选；环境变量存在时以环境变量为准）。
             * 仅供内网开发联调：经 Nacos 下发的配置里直接写入口令。
             * 生产环境应留空，改用 accessKeyEnv/secretKeyEnv 指向的环境变量注入。
             */
            private String accessKey;
            private String secretKey;

            public String getAccessKey()
            {
                return accessKey;
            }

            public void setAccessKey(String accessKey)
            {
                this.accessKey = accessKey;
            }

            public String getSecretKey()
            {
                return secretKey;
            }

            public void setSecretKey(String secretKey)
            {
                this.secretKey = secretKey;
            }

            public String getEndpoint()
            {
                return endpoint;
            }

            public void setEndpoint(String endpoint)
            {
                this.endpoint = endpoint;
            }

            public boolean isSecure()
            {
                return secure;
            }

            public void setSecure(boolean secure)
            {
                this.secure = secure;
            }

            public String getAccessKeyEnv()
            {
                return accessKeyEnv;
            }

            public void setAccessKeyEnv(String accessKeyEnv)
            {
                this.accessKeyEnv = accessKeyEnv;
            }

            public String getSecretKeyEnv()
            {
                return secretKeyEnv;
            }

            public void setSecretKeyEnv(String secretKeyEnv)
            {
                this.secretKeyEnv = secretKeyEnv;
            }
        }
    }

    public static class Upload
    {
        /** 单文件上限（默认 20 MiB） */
        private long maxBytes = 20L * 1024 * 1024;

        public long getMaxBytes()
        {
            return maxBytes;
        }

        public void setMaxBytes(long maxBytes)
        {
            this.maxBytes = maxBytes;
        }
    }

    public static class Result
    {
        /** manifest 读取上限 */
        private long maxManifestBytes = 4L * 1024 * 1024;

        /** structure 读取上限 */
        private long maxStructureBytes = 16L * 1024 * 1024;

        /** 单个资产读取上限 */
        private long maxAssetBytes = 8L * 1024 * 1024;

        public long getMaxManifestBytes()
        {
            return maxManifestBytes;
        }

        public void setMaxManifestBytes(long maxManifestBytes)
        {
            this.maxManifestBytes = maxManifestBytes;
        }

        public long getMaxStructureBytes()
        {
            return maxStructureBytes;
        }

        public void setMaxStructureBytes(long maxStructureBytes)
        {
            this.maxStructureBytes = maxStructureBytes;
        }

        public long getMaxAssetBytes()
        {
            return maxAssetBytes;
        }

        public void setMaxAssetBytes(long maxAssetBytes)
        {
            this.maxAssetBytes = maxAssetBytes;
        }
    }

    /** AI 填充匹配端点配置（cmp.ai.*）。 */
    public static class Ai
    {
        /** 匹配端点基址；空 = 未配置，保留人工入口（不调用真实 AI） */
        private String baseUrl = "";

        /**
         * 完整调用路径（TASK-CMP-AI-AGENT-06 AG02）。空 = 使用历史默认
         * {@code /internal/v1/cmp/title-mappings}（兼容 T5 本机桩）。
         * 平台智能体的实际路径以 AG01 确认后的接口文档为准。
         */
        private String path = "";

        /** HTTP 方法（POST/PUT）；默认 POST。 */
        private String method = "POST";

        /** 智能体标识（平台配置的 agentId 等）。空 = 不下发标识字段。 */
        private String agentId = "";

        /** 智能体标识放置位置：QUERY / HEADER / BODY / NONE。 */
        private String agentIdLocation = "NONE";

        /** 智能体标识在 HEADER/QUERY/BODY 中使用的字段名。 */
        private String agentIdParam = "agentId";

        /**
         * 服务鉴权方式：NONE / HEADER / QUERY / BASIC。
         * 凭据不落配置：只写环境变量名（tokenEnv/usernameEnv/passwordEnv）。
         */
        private String authMode = "NONE";

        /** HEADER/QUERY 鉴权的字段名，如 Authorization。 */
        private String authHeader = "Authorization";

        /** HEADER/QUERY 鉴权前缀，如 "Bearer "。 */
        private String authPrefix = "";

        /** 凭据来源的环境变量名（不直接存凭据值）。 */
        private String tokenEnv = "";

        private String usernameEnv = "";

        private String passwordEnv = "";

        /**
         * 结果提取路径（点号分隔，如 {@code data.output}）。空 = 响应本身即结果对象。
         * 平台若把完整 JSON 放在某个文本字段里，用 {@code data.output} + parseText=true。
         */
        private String resultPath = "";

        /** 提取到的字段是否为 JSON 文本（需二次解析）。 */
        private boolean resultParseText = false;

        private int connectTimeoutMs = 3000;

        private int readTimeoutMs = 20000;

        /** 响应体上限 */
        private int maxResponseBytes = 8 * 1024 * 1024;

        /** 出站请求体 UTF-8 字节上限（r9：发包前拒绝） */
        private int maxRequestBytes = 1024 * 1024;

        /** 两棵树节点总数上限（r9：发包前拒绝） */
        private int maxNodes = 2000;

        public String getBaseUrl()
        {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl)
        {
            this.baseUrl = baseUrl;
        }

        public String getPath()
        {
            return path;
        }

        public void setPath(String path)
        {
            this.path = path;
        }

        public String getMethod()
        {
            return method;
        }

        public void setMethod(String method)
        {
            this.method = method;
        }

        public String getAgentId()
        {
            return agentId;
        }

        public void setAgentId(String agentId)
        {
            this.agentId = agentId;
        }

        public String getAgentIdLocation()
        {
            return agentIdLocation;
        }

        public void setAgentIdLocation(String agentIdLocation)
        {
            this.agentIdLocation = agentIdLocation;
        }

        public String getAgentIdParam()
        {
            return agentIdParam;
        }

        public void setAgentIdParam(String agentIdParam)
        {
            this.agentIdParam = agentIdParam;
        }

        public String getAuthMode()
        {
            return authMode;
        }

        public void setAuthMode(String authMode)
        {
            this.authMode = authMode;
        }

        public String getAuthHeader()
        {
            return authHeader;
        }

        public void setAuthHeader(String authHeader)
        {
            this.authHeader = authHeader;
        }

        public String getAuthPrefix()
        {
            return authPrefix;
        }

        public void setAuthPrefix(String authPrefix)
        {
            this.authPrefix = authPrefix;
        }

        public String getTokenEnv()
        {
            return tokenEnv;
        }

        public void setTokenEnv(String tokenEnv)
        {
            this.tokenEnv = tokenEnv;
        }

        public String getUsernameEnv()
        {
            return usernameEnv;
        }

        public void setUsernameEnv(String usernameEnv)
        {
            this.usernameEnv = usernameEnv;
        }

        public String getPasswordEnv()
        {
            return passwordEnv;
        }

        public void setPasswordEnv(String passwordEnv)
        {
            this.passwordEnv = passwordEnv;
        }

        public String getResultPath()
        {
            return resultPath;
        }

        public void setResultPath(String resultPath)
        {
            this.resultPath = resultPath;
        }

        public boolean isResultParseText()
        {
            return resultParseText;
        }

        public void setResultParseText(boolean resultParseText)
        {
            this.resultParseText = resultParseText;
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

        public int getMaxResponseBytes()
        {
            return maxResponseBytes;
        }

        public void setMaxResponseBytes(int maxResponseBytes)
        {
            this.maxResponseBytes = maxResponseBytes;
        }

        public int getMaxRequestBytes()
        {
            return maxRequestBytes;
        }

        public void setMaxRequestBytes(int maxRequestBytes)
        {
            this.maxRequestBytes = maxRequestBytes;
        }

        public int getMaxNodes()
        {
            return maxNodes;
        }

        public void setMaxNodes(int maxNodes)
        {
            this.maxNodes = maxNodes;
        }
    }
}
