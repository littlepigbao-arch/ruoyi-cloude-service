package com.ruoyi.cmp.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * CmpAiClient 的 JDK HttpURLConnection 实现（无新增依赖）。
 *
 * TASK-CMP-AI-AGENT-06 AG02：按平台智能体协议适配出站调用——
 * <ul>
 * <li>完整路径、HTTP 方法可配置（缺省保留历史 {@code /internal/v1/cmp/title-mappings}，兼容本机桩）；</li>
 * <li>智能体标识可按 QUERY / HEADER / BODY 下发（位置与字段名可配置）；</li>
 * <li>服务鉴权支持 NONE / HEADER / QUERY / BASIC，<b>凭据只从环境变量读取</b>，不落配置、不进日志；</li>
 * <li>结果提取路径（点号）与"字段内 JSON 文本"二次解析可配置；</li>
 * <li>请求与响应大小在发包前/读入时限制；失败按传输/协议/鉴权/配置分类。</li>
 * </ul>
 *
 * 日志与异常不含标题原文、完整报文与凭据（§4 标题数据边界）。
 *
 * @author ruoyi
 */
public class HttpCmpAiClient implements CmpAiClient
{
    /** 严格 JSON 读取器：要求输入**恰好一个** JSON 值（尾随内容即失败）。 */
    private static final com.fasterxml.jackson.databind.ObjectReader STRICT_READER =
            new ObjectMapper().reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 允许的 HTTP 方法：本客户端总是携带请求体，故只接受 PUT/POST。 */
    private static final java.util.Set<String> ALLOWED_METHODS =
            new java.util.HashSet<>(java.util.Arrays.asList("POST", "PUT"));

    /** 允许的服务鉴权模式（显式枚举；未知值一律按配置错误拒绝）。 */
    private static final java.util.Set<String> ALLOWED_AUTH_MODES =
            new java.util.HashSet<>(java.util.Arrays.asList("NONE", "HEADER", "QUERY", "BASIC"));

    /** 允许的智能体标识位置（显式枚举）。 */
    private static final java.util.Set<String> ALLOWED_ID_LOCATIONS =
            new java.util.HashSet<>(java.util.Arrays.asList("NONE", "QUERY", "HEADER", "BODY"));

    /** 历史默认路径（T5 本机桩使用；未配置 path 时保持不变）。 */
    public static final String DEFAULT_PATH = "/internal/v1/cmp/title-mappings";

    private final String baseUrl;
    private final String path;
    private final String method;
    private final String agentId;
    private final String agentIdLocation;
    private final String agentIdParam;
    private final String authMode;
    private final String authHeader;
    private final String authPrefix;
    private final String token;
    private final String basicAuth;
    private final String resultPath;
    private final boolean resultParseText;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxResponseBytes;
    private final int maxRequestBytes;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 历史构造（T5 本机桩）：默认路径 + 无标识 + 无鉴权。 */
    public HttpCmpAiClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs, int maxResponseBytes)
    {
        this(baseUrl, connectTimeoutMs, readTimeoutMs, maxResponseBytes, 0);
    }

    public HttpCmpAiClient(String baseUrl, int connectTimeoutMs, int readTimeoutMs,
                           int maxResponseBytes, int maxRequestBytes)
    {
        this(baseUrl, DEFAULT_PATH, "POST", "", "NONE", "agentId",
                "NONE", "Authorization", "", null, null, "", false,
                connectTimeoutMs, readTimeoutMs, maxResponseBytes, maxRequestBytes);
    }

    /**
     * 完整构造（AG06）：所有协议差异由配置注入；凭据以已解析的 token/basicAuth 传入，
     * 由 {@link #from(CmpProperties)} 负责从环境变量取值。
     */
    public HttpCmpAiClient(String baseUrl, String path, String method, String agentId,
                           String agentIdLocation, String agentIdParam,
                           String authMode, String authHeader, String authPrefix,
                           String token, String basicAuth, String resultPath, boolean resultParseText,
                           int connectTimeoutMs, int readTimeoutMs,
                           int maxResponseBytes, int maxRequestBytes)
    {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        if (trimmed.endsWith("/"))
        {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        this.baseUrl = trimmed;
        String p = path == null ? "" : path.trim();
        if (p.isEmpty())
        {
            p = DEFAULT_PATH;
        }
        if (!p.startsWith("/"))
        {
            p = "/" + p;
        }
        this.path = p;
        this.method = method == null || method.trim().isEmpty() ? "POST" : method.trim().toUpperCase();
        this.agentId = agentId == null ? "" : agentId.trim();
        this.agentIdLocation = agentIdLocation == null ? "NONE" : agentIdLocation.trim().toUpperCase();
        this.agentIdParam = agentIdParam == null || agentIdParam.trim().isEmpty() ? "agentId" : agentIdParam.trim();
        this.authMode = authMode == null ? "NONE" : authMode.trim().toUpperCase();
        this.authHeader = authHeader == null || authHeader.trim().isEmpty() ? "Authorization" : authHeader.trim();
        this.authPrefix = authPrefix == null ? "" : authPrefix;
        this.token = token;
        this.basicAuth = basicAuth;
        this.resultPath = resultPath == null ? "" : resultPath.trim();
        this.resultParseText = resultParseText;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxResponseBytes = maxResponseBytes > 0 ? maxResponseBytes : Integer.MAX_VALUE;
        this.maxRequestBytes = maxRequestBytes > 0 ? maxRequestBytes : Integer.MAX_VALUE;
    }

    /**
     * 从配置装配客户端。凭据通过 {@code tokenEnv} / {@code usernameEnv+passwordEnv}
     * 指定的环境变量读取；配置里只有变量名。
     */
    public static HttpCmpAiClient from(CmpProperties props)
    {
        CmpProperties.Ai ai = props.getAi();
        String token = env(ai.getTokenEnv());
        String user = env(ai.getUsernameEnv());
        String pass = env(ai.getPasswordEnv());
        String basic = (user != null && pass != null)
                ? "Basic " + Base64.getEncoder().encodeToString(
                        (user + ":" + pass).getBytes(StandardCharsets.UTF_8))
                : null;
        return new HttpCmpAiClient(ai.getBaseUrl(), ai.getPath(), ai.getMethod(),
                ai.getAgentId(), ai.getAgentIdLocation(), ai.getAgentIdParam(),
                ai.getAuthMode(), ai.getAuthHeader(), ai.getAuthPrefix(),
                token, basic, ai.getResultPath(), ai.isResultParseText(),
                ai.getConnectTimeoutMs(), ai.getReadTimeoutMs(),
                ai.getMaxResponseBytes(), ai.getMaxRequestBytes());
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

    @Override
    public ObjectNode call(ObjectNode wireRequest) throws CmpAiException
    {
        if (baseUrl.isEmpty())
        {
            throw CmpAiException.notConfigured("AI 匹配地址未配置（cmp.ai.base-url）");
        }
        // r1 整改：配置在**发包前**整体校验——非法方法/鉴权模式/标识位置一律零请求拒绝，
        // 避免"配置写错却发出无鉴权请求"。
        requireValidConfiguration();
        requireAuthConfigured();

        ObjectNode body = wireRequest.deepCopy();
        String query = "";
        String bodyAgentParam = null;
        if (!agentId.isEmpty())
        {
            if ("QUERY".equals(agentIdLocation))
            {
                query = appendQuery(query, agentIdParam, agentId);
            }
            else if ("BODY".equals(agentIdLocation))
            {
                bodyAgentParam = agentIdParam;
            }
        }
        if ("QUERY".equals(authMode))
        {
            query = appendQuery(query, authHeader, authValue());
        }

        // BODY 位置：标识作为请求体顶层字段并入，**先组装再定长**（否则流长度与实际不符）
        if (bodyAgentParam != null)
        {
            ObjectNode wrapped = mapper.createObjectNode();
            wrapped.put(bodyAgentParam, agentId);
            wrapped.setAll(body);
            body = wrapped;
        }
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        if (payload.length > maxRequestBytes)
        {
            throw CmpAiException.protocol("AI 请求体超过上限（" + maxRequestBytes + "B），未发送");
        }

        String location = baseUrl + path + query;
        HttpURLConnection conn;
        try
        {
            conn = (HttpURLConnection) new URL(location).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (!agentId.isEmpty() && "HEADER".equals(agentIdLocation))
            {
                conn.setRequestProperty(agentIdParam, agentId);
            }
            if ("HEADER".equals(authMode))
            {
                conn.setRequestProperty(authHeader, authValue());
            }
            else if ("BASIC".equals(authMode))
            {
                conn.setRequestProperty("Authorization", basicAuth);
            }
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
        byte[] raw;
        try
        {
            status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            raw = readBounded(in);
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
            if (status == 401 || status == 403)
            {
                throw CmpAiException.auth("AI 平台鉴权失败（HTTP " + status + "）");
            }
            throw CmpAiException.protocol("AI 匹配端点返回非 2xx（HTTP " + status + "）");
        }
        return extractResult(raw);
    }

    /**
     * 配置合法性（r1 整改）：HTTP 方法、鉴权模式、标识位置都必须是显式枚举值。
     * 非法值按"配置错误"返回且**不发出任何请求**——只有明确写 NONE 才允许匿名。
     */
    private void requireValidConfiguration() throws CmpAiException
    {
        if (!ALLOWED_METHODS.contains(method))
        {
            throw CmpAiException.notConfigured(
                    "AI 调用方法不受支持：" + method + "（本客户端携带请求体，仅支持 POST/PUT）");
        }
        if (!ALLOWED_AUTH_MODES.contains(authMode))
        {
            throw CmpAiException.notConfigured(
                    "AI 鉴权模式配置非法：" + authMode + "（仅支持 NONE/HEADER/QUERY/BASIC）");
        }
        if (!ALLOWED_ID_LOCATIONS.contains(agentIdLocation))
        {
            throw CmpAiException.notConfigured(
                    "智能体标识位置配置非法：" + agentIdLocation + "（仅支持 NONE/QUERY/HEADER/BODY）");
        }
        if (!agentId.isEmpty() && "NONE".equals(agentIdLocation))
        {
            throw CmpAiException.notConfigured(
                    "已配置智能体标识但位置为 NONE，标识不会被下发（请设置 agent-id-location）");
        }
        if ("BASIC".equals(authMode) && !"HEADER".equals(authHeader) && !"Authorization".equals(authHeader))
        {
            throw CmpAiException.notConfigured("BASIC 鉴权仅支持 Authorization 头");
        }
        // r2 整改：HTTP 头名大小写无关——智能体标识头与鉴权头同名会互相覆盖，
        // 必须在出站前拒绝（否则后写入的鉴权值会顶掉标识，或反之）。
        if ("HEADER".equals(agentIdLocation) && !agentId.isEmpty()
                && ("HEADER".equals(authMode) || "BASIC".equals(authMode))
                && agentIdParam.equalsIgnoreCase(effectiveAuthHeader()))
        {
            throw CmpAiException.notConfigured(
                    "智能体标识头与鉴权头同名（" + agentIdParam + "，HTTP 头大小写无关），"
                            + "二者会互相覆盖；请改用不同的头名或把标识放到 QUERY/BODY");
        }
    }

    /** 实际用于鉴权值的头名（BASIC 固定 Authorization）。 */
    private String effectiveAuthHeader()
    {
        return "BASIC".equals(authMode) ? "Authorization" : authHeader;
    }

    /** 鉴权方式要求凭据但环境变量缺失：配置缺失，可恢复（保留人工入口）。 */
    private void requireAuthConfigured() throws CmpAiException
    {
        if (("HEADER".equals(authMode) || "QUERY".equals(authMode)) && token == null)
        {
            throw CmpAiException.notConfigured("AI 服务鉴权凭据未配置（token 环境变量未设置）");
        }
        if ("BASIC".equals(authMode) && basicAuth == null)
        {
            throw CmpAiException.notConfigured("AI 服务鉴权凭据未配置（用户名/密码环境变量未设置）");
        }
    }

    private String authValue()
    {
        return authPrefix + token;
    }

    private static String appendQuery(String query, String name, String value)
    {
        if (value == null || value.isEmpty())
        {
            return query;
        }
        String seg;
        try
        {
            seg = URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8");
        }
        catch (Exception e)
        {
            seg = name + "=" + value;
        }
        return query.isEmpty() ? "?" + seg : query + "&" + seg;
    }

    /**
     * 按 {@code resultPath} 提取结果对象；{@code resultParseText} 时把该字段当 JSON 文本二次解析。
     * 未配置路径时，响应本身即结果对象（兼容历史契约）。
     */
    private ObjectNode extractResult(byte[] raw) throws CmpAiException
    {
        JsonNode root;
        try
        {
            // r2 整改：外层响应同样要求**恰好一个** JSON 对象——尾随说明文字或第二个值一律拒绝
            root = STRICT_READER.readTree(raw);
        }
        catch (Exception e)
        {
            throw CmpAiException.protocol("AI 匹配响应必须只含一个 JSON 对象（存在多余内容或格式非法）");
        }
        if (root == null || !root.isObject())
        {
            throw CmpAiException.protocol("AI 匹配响应须为 JSON 对象");
        }
        if (resultPath.isEmpty())
        {
            return (ObjectNode) root;
        }
        JsonNode node = root;
        for (String seg : resultPath.split("\\."))
        {
            if (node == null || seg.isEmpty())
            {
                continue;
            }
            node = node.get(seg);
        }
        if (node == null || node.isNull())
        {
            throw CmpAiException.protocol("AI 匹配响应缺少结果字段（" + resultPath + "）");
        }
        if (resultParseText)
        {
            if (!node.isTextual())
            {
                throw CmpAiException.protocol("结果字段不是 JSON 文本（" + resultPath + "）");
            }
            try
            {
                // r1 整改：内层文本必须**恰好一个** JSON 对象；尾随说明文字或第二个值一律拒绝
                node = STRICT_READER.readTree(node.asText());
            }
            catch (Exception e)
            {
                throw CmpAiException.protocol(
                        "结果字段必须只含一个 JSON 对象（" + resultPath + "）：存在多余内容或格式非法");
            }
        }
        if (!node.isObject())
        {
            throw CmpAiException.protocol("结果字段不是 JSON 对象（" + resultPath + "）");
        }
        return (ObjectNode) node;
    }

    /** 有界读取：超过 maxResponseBytes 即拒绝。 */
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
