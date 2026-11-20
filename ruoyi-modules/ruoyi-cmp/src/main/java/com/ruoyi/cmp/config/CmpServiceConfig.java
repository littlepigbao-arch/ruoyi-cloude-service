package com.ruoyi.cmp.config;

import com.ruoyi.cmp.ai.CmpAiClient;
import com.ruoyi.cmp.ai.HttpCmpAiClient;
import com.ruoyi.cmp.python.CmpPythonClient;
import com.ruoyi.cmp.python.HttpCmpPythonClient;
import com.ruoyi.cmp.storage.LocalDirObjectStorage;
import com.ruoyi.cmp.storage.MinioObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorage;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * CMP Bean 装配
 *
 * @author ruoyi
 */
@Configuration
@EnableConfigurationProperties(CmpProperties.class)
public class CmpServiceConfig
{
    private static final Logger log = LoggerFactory.getLogger(CmpServiceConfig.class);

    /**
     * 对象存储后端：cmp.storage.backend=local|minio
     */
    @Bean
    public ObjectStorage cmpObjectStorage(CmpProperties props)
    {
        String backend = props.getStorage().getBackend();
        if ("minio".equalsIgnoreCase(backend))
        {
            CmpProperties.Storage.Minio minio = props.getStorage().getMinio();
            String endpoint = resolveEnvPlaceholder(minio.getEndpoint());
            // 凭据来源优先级：环境变量（不落配置）> 配置明文（内网开发联调）。
            String ak = firstNonEmpty(env(minio.getAccessKeyEnv()), minio.getAccessKey());
            String sk = firstNonEmpty(env(minio.getSecretKeyEnv()), minio.getSecretKey());
            if (endpoint == null || endpoint.isEmpty() || ak == null || ak.isEmpty() || sk == null || sk.isEmpty())
            {
                throw new IllegalStateException(
                        "cmp.storage.backend=minio 但端点/凭据缺失（端点 " + minio.getEndpoint()
                                + "；凭据取环境变量 " + minio.getAccessKeyEnv() + "/"
                                + minio.getSecretKeyEnv() + " 或配置 cmp.storage.minio.access-key/secret-key）");
            }
            MinioClient client = MinioClient.builder()
                    .endpoint(endpoint)
                    .credentials(ak, sk)
                    .build();
            log.info("CMP 对象存储后端: minio @ {}", endpoint);
            return new MinioObjectStorage(client);
        }
        String root = props.getStorage().getLocal().getRoot();
        log.info("CMP 对象存储后端: local @ {}", root);
        return new LocalDirObjectStorage(root);
    }

    /**
     * Python 内部接口客户端
     */
    @Bean
    public CmpPythonClient cmpPythonClient(CmpProperties props)
    {
        return new HttpCmpPythonClient(
                props.getPython().getBaseUrl(),
                props.getPython().getConnectTimeoutMs(),
                props.getPython().getReadTimeoutMs(),
                // 轻量 status 查询专用有界时限（§5.1：短于前端 10s 上限）
                props.getPython().getStatusConnectTimeoutMs(),
                props.getPython().getStatusReadTimeoutMs());
    }

    /**
     * AI 填充匹配端点客户端（TASK-CMP-AI-FILL-05）。
     *
     * 未配置 cmp.ai.base-url 时返回 fail-closed 客户端：调用即抛
     * AI_FILL_NOT_CONFIGURED，人工填充入口不受影响。
     */
    @Bean
    public CmpAiClient cmpAiClient(CmpProperties props)
    {
        CmpProperties.Ai ai = props.getAi();
        // r10：正式 Bean 必须携带出站请求体上限（发包前拒绝超限请求）
        return new HttpCmpAiClient(ai.getBaseUrl(), ai.getConnectTimeoutMs(),
                ai.getReadTimeoutMs(), ai.getMaxResponseBytes(), ai.getMaxRequestBytes());
    }

    /**
     * 支持 "${ENV_NAME:default}" 形态的外部化端点配置
     */
    private static String resolveEnvPlaceholder(String value)
    {
        if (value == null)
        {
            return null;
        }
        String v = value.trim();
        if (v.startsWith("${") && v.endsWith("}"))
        {
            String inner = v.substring(2, v.length() - 1);
            int colon = inner.indexOf(':');
            String name = colon >= 0 ? inner.substring(0, colon) : inner;
            String def = colon >= 0 ? inner.substring(colon + 1) : "";
            String fromEnv = System.getenv(name);
            return fromEnv != null && !fromEnv.isEmpty() ? fromEnv : def;
        }
        return v;
    }

    private static String env(String name)
    {
        String v = System.getenv(name);
        return v == null ? "" : v.trim();
    }

    /** 取第一个非空值；两者皆空返回 null（交由调用方 fail closed）。 */
    private static String firstNonEmpty(String first, String second)
    {
        if (first != null && !first.trim().isEmpty())
        {
            return first.trim();
        }
        if (second != null && !second.trim().isEmpty())
        {
            return second.trim();
        }
        return null;
    }
}
