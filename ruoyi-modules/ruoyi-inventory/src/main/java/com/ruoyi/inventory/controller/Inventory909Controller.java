package com.ruoyi.inventory.controller;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import com.ruoyi.inventory.client.Inventory909Client;
import com.ruoyi.inventory.client.Inventory909Download;
import com.ruoyi.inventory.client.Inventory909Exception;
import com.ruoyi.inventory.config.Inventory909Properties;
import com.ruoyi.inventory.domain.dto.Inventory909ErrorResponse;
import com.ruoyi.inventory.service.Inventory909OwnershipService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * C909 单机清册 P2 对外 API（转发 8848 /api/v1/inventory909）。
 *
 * 服务内路由与对外前缀一致：/inventory909/**（网关映射见交付报告；与 C919 的 /v1/** 互不影响）。
 *
 *   POST /inventory909/uploads                  multipart 透传（role + file），返回 8848 的 file_id
 *   POST /inventory909/jobs                     提交任务（Idempotency-Key 透传），202
 *   GET  /inventory909/jobs/{jobId}             轻量状态
 *   GET  /inventory909/jobs/{jobId}/download    成果 ZIP 流式转发
 *   GET  /inventory909/healthz                  909 上游/worker 就绪
 *
 * 身份：只用若依登录态（SecurityUtils，经 Inventory909OwnershipService），
 * 转发时以 X-Operator=userId + 配置的 X-API-Key 调 8848；不读请求体 owner，
 * 不把浏览器 Authorization 透传给 8848。
 *
 * 归属：上传/提交成功后登记 ownership；状态/下载前二次校验，跨所有者按 404（契约 §1）。
 *
 * 错误：8848 的 4xx 业务错误体（code/message/role/details）原样透传；
 * 上游 5xx → 502（保留错误体）；超时/连接失败/未配置 → 503（P2-12：C919 不受影响）。
 *
 * @author ruoyi
 */
@RestController
@RequestMapping("/inventory909")
public class Inventory909Controller
{
    private static final String ZIP = "application/zip";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final String SHA256_HEADER = "X-Content-SHA256";
    private static final int COPY_BUFFER = 64 * 1024;

    private final Inventory909Client client;
    private final Inventory909OwnershipService ownership;
    private final Inventory909Properties properties;

    public Inventory909Controller(Inventory909Client client, Inventory909OwnershipService ownership,
                                  Inventory909Properties properties)
    {
        this.client = client;
        this.ownership = ownership;
        this.properties = properties;
    }

    // ---------------- 上传 ----------------

    /** multipart 原样透传；上游 201 后登记 file_id 归属。 */
    @PostMapping("/uploads")
    public ResponseEntity<byte[]> upload(HttpServletRequest request)
    {
        String operator = ownership.requireOperator();
        byte[] body = readBody(request, properties.getMaxUploadBytes(), "FILE_TOO_LARGE",
                "上传文件超过 909 上限");
        Inventory909Client.JsonResponse response = client.exchange("POST", "/uploads", operator, null,
                request.getContentType(), body);
        ResponseEntity<byte[]> entity = passthrough(response);
        if (response.isSuccess())
        {
            String fileId = Inventory909Json.extractId(response.body, "file_id");
            if (fileId == null)
            {
                throw new Inventory909Exception(502, "BAD_RESPONSE", "909 上传响应缺少 file_id");
            }
            ownership.recordFile(fileId);
        }
        return entity;
    }

    // ---------------- 任务 ----------------

    /**
     * 提交任务：先校验请求体里每个 file_id 都属于当前登录用户，再带 Idempotency-Key 转发；
     * 上游 202 后登记 job_id 归属（重放沿用原归属）。
     */
    @PostMapping("/jobs")
    public ResponseEntity<byte[]> submitJob(HttpServletRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false)
                                                    String idempotencyKey)
    {
        String operator = ownership.requireOperator();
        byte[] body = readBody(request, properties.getUpstream().getMaxJsonBytes(), "INVALID_PARAM",
                "任务请求体超过 909 上限");
        ownership.requireFilesOwned(Inventory909Json.fileIds(body));
        Inventory909Client.JsonResponse response = client.exchange("POST", "/jobs", operator, idempotencyKey,
                request.getContentType() == null ? JSON : request.getContentType(), body);
        ResponseEntity<byte[]> entity = passthrough(response);
        if (response.isSuccess())
        {
            String jobId = Inventory909Json.extractId(response.body, "job_id");
            if (jobId == null)
            {
                throw new Inventory909Exception(502, "BAD_RESPONSE", "909 提交响应缺少 job_id");
            }
            ownership.recordJob(jobId);
        }
        return entity;
    }

    /** 查询任务状态（仅任务归属人）。 */
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<byte[]> jobStatus(@PathVariable String jobId)
    {
        String id = segment(jobId);
        ownership.requireJobOwned(id);
        String operator = ownership.requireOperator();
        return passthrough(client.exchange("GET", "/jobs/" + id, operator, null, null, null));
    }

    /**
     * 下载成果 ZIP：服务端流式转发（不把大文件塞进 JSON），
     * 文件名按 8848 的 Content-Disposition（含 filename*）解析后回给浏览器。
     * 909 首版 8848 直接流式返回，不转发任何业务鉴权头到对象存储。
     */
    @GetMapping("/jobs/{jobId}/download")
    public ResponseEntity<byte[]> downloadJob(@PathVariable String jobId, HttpServletResponse response)
            throws IOException
    {
        String id = segment(jobId);
        ownership.requireJobOwned(id);
        String operator = ownership.requireOperator();
        try (Inventory909Download download = client.open("/jobs/" + id + "/download", operator))
        {
            if (!download.isSuccess())
            {
                return passthrough(new Inventory909Client.JsonResponse(download.getStatus(),
                        download.getContentType(), download.getErrorBody()));
            }
            stream(download, response, id);
            // 已通过 Servlet 输出流写出。
            return null;
        }
    }

    // ---------------- 健康 ----------------

    /** 909 上游/worker 就绪（不暴露密钥；未配置明确报 NOT_CONFIGURED，不影响 C919）。 */
    @GetMapping("/healthz")
    public ResponseEntity<byte[]> health()
    {
        String operator = ownership.requireOperator();
        return passthrough(client.exchange("GET", "/healthz", operator, null, null, null));
    }

    // ---------------- 错误 ----------------

    /** 909 统一错误体：{"error":{"code","message","role","details"}}。 */
    @ExceptionHandler(Inventory909Exception.class)
    public ResponseEntity<byte[]> onInventory909Error(Inventory909Exception error)
    {
        Inventory909ErrorResponse payload = Inventory909ErrorResponse.of(error.getCode(), error.getMessage(),
                error.getRole(), error.getDetails());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setCacheControl("no-store");
        int status = error.getStatus();
        if (status < 400 || status > 599)
        {
            status = 500;
        }
        return new ResponseEntity<byte[]>(Inventory909Json.write(payload), headers, HttpStatus.valueOf(status));
    }

    // ---------------- 内部 ----------------

    /** 转发非下载响应：4xx 业务错误原样透传；上游 5xx 映射 502（保留错误体）。 */
    private static ResponseEntity<byte[]> passthrough(Inventory909Client.JsonResponse result)
    {
        HttpHeaders headers = new HttpHeaders();
        if (result.contentType != null)
        {
            headers.setContentType(parseMediaType(result.contentType));
        }
        headers.setCacheControl("no-store");
        int status = result.status;
        if (status >= 500)
        {
            status = HttpStatus.BAD_GATEWAY.value();
        }
        if (status < 100 || status > 599)
        {
            status = HttpStatus.BAD_GATEWAY.value();
        }
        return new ResponseEntity<byte[]>(result.body == null ? new byte[0] : result.body, headers,
                HttpStatus.valueOf(status));
    }

    private static void stream(Inventory909Download download, HttpServletResponse response, String jobId)
            throws IOException
    {
        String fallbackName = "inventory909-" + jobId + ".zip";
        response.reset();
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(download.getContentType() == null ? ZIP : download.getContentType());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                Inventory909ContentDisposition.toHeader(download.getContentDisposition(), fallbackName));
        if (download.getContentLength() >= 0)
        {
            response.setContentLengthLong(download.getContentLength());
        }
        if (download.getContentSha256() != null)
        {
            response.setHeader(SHA256_HEADER, download.getContentSha256());
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        OutputStream output = response.getOutputStream();
        InputStream input = download.getStream();
        byte[] buffer = new byte[COPY_BUFFER];
        int read;
        while ((read = input.read(buffer)) != -1)
        {
            output.write(buffer, 0, read);
        }
        output.flush();
    }

    /** 路径段只允许安全字符，防止路径穿越。 */
    private static String segment(String id)
    {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,80}") || id.startsWith("."))
        {
            throw new Inventory909Exception(400, "INVALID_PARAM", "任务或文件标识非法");
        }
        return id;
    }

    /** 读取原始请求体（multipart 或 JSON 原样字节），超过上限提前 400。 */
    private static byte[] readBody(HttpServletRequest request, long maxBytes, String tooLargeCode,
                                   String tooLargeMessage)
    {
        long declared = request.getContentLengthLong();
        if (declared > maxBytes)
        {
            throw new Inventory909Exception(400, tooLargeCode, tooLargeMessage);
        }
        try (InputStream input = request.getInputStream())
        {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[COPY_BUFFER];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1)
            {
                total += read;
                if (total > maxBytes)
                {
                    throw new Inventory909Exception(400, tooLargeCode, tooLargeMessage);
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
        catch (IOException e)
        {
            throw new Inventory909Exception(400, "INVALID_PARAM", "请求体读取失败", e);
        }
    }

    private static MediaType parseMediaType(String value)
    {
        try
        {
            return MediaType.parseMediaType(value);
        }
        catch (Exception e)
        {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}
