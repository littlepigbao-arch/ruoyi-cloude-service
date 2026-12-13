package com.ruoyi.inventory.controller;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.inventory.client.InventoryClient;
import com.ruoyi.inventory.client.InventoryClientException;
import com.ruoyi.inventory.client.InventoryPresignedDownload;
import com.ruoyi.inventory.service.InventoryOwnershipException;
import com.ruoyi.inventory.service.InventoryOwnershipService;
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
 * 单机清册对外 API（转发内网 8848 清册 Python 服务）
 *
 * 服务内路由 /v1/**（网关 /inventory/v1/** StripPrefix=1，与 cmp 的 /cmp/v1/** 同模式）。
 * 上游响应原样透传（8848 返回的 JSON 形状由前端解析；错误体同样是原样透传的可读文本）。
 *
 * 任务归属（FE07）：本服务对所有用户共用一个 8848 服务端密钥，账号级隔离由
 * inventory_task_owner 表承担——提交时解析上游返回的任务 ID 记录 owner，
 * 状态/继续/下载前校验当前登录用户（本人或超管），非本人 403。
 *
 * 前端路径映射（前端 baseURL /prod-api/inventory，URL 含 /v1）：
 *   POST /v1/references                  → 上游 /api/v1/inventory/references
 *   POST /v1/jobs                        → 上游 /api/v1/inventory/jobs
 *   GET  /v1/jobs/{jobId}                → 上游 /api/v1/inventory/jobs/{jobId}
 *   POST /v1/jobs/{jobId}/continue       → 上游 /api/v1/inventory/jobs/{jobId}/continue
 *   GET  /v1/jobs/{jobId}/download       → 上游 /api/v1/inventory/jobs/{jobId}/download
 *   POST /v1/comparisons                 → 上游 /api/v1/inventory/comparisons
 *   GET  /v1/comparisons/{id}            → 上游 /api/v1/inventory/comparisons/{id}
 *   GET  /v1/comparisons/{id}/download   → 上游 /api/v1/inventory/comparisons/{id}/download
 *   GET  /v1/healthz                     → 上游 /api/v1/inventory/healthz
 *
 * @author ruoyi
 */
@RestController
@RequestMapping("/v1")
public class InventoryController
{
    private final InventoryClient client;
    private final InventoryOwnershipService ownership;
    private final InventoryPresignedDownload presignedDownload;
    private final ObjectMapper mapper = new ObjectMapper();

    public InventoryController(InventoryClient client, InventoryOwnershipService ownership,
                               InventoryPresignedDownload presignedDownload)
    {
        this.client = client;
        this.ownership = ownership;
        this.presignedDownload = presignedDownload;
    }

    // ---------------- 生成 ----------------

    /** 上传参考软件清册（单文件 XLSX，32 MiB 上限由上游强制）。multipart 原样透传；成功记录 file_id 归属。 */
    @PostMapping("/references")
    public ResponseEntity<byte[]> uploadReference(HttpServletRequest request)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        InventoryClient.Result result = client.exchange("POST", "/references", null,
                request.getContentType(), body, false);
        ResponseEntity<byte[]> response = passthrough(result);
        recordOnSuccess(response, result.body, "file_id", InventoryOwnershipService.KIND_REFERENCE);
        return response;
    }

    /** 提交生成任务（Idempotency-Key 必带，重复提交沿用原键）；引用的参考清册须为本账号上传。 */
    @PostMapping("/jobs")
    public ResponseEntity<byte[]> submitJob(HttpServletRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        String referenceId = TaskJson.extractReferenceId(body);
        if (referenceId != null)
        {
            ownership.requireOwnedReference(referenceId);
        }
        InventoryClient.Result result = client.exchange("POST", "/jobs", idempotencyKey,
                request.getContentType(), body, false);
        ResponseEntity<byte[]> response = passthrough(result);
        recordOnSuccess(response, result.body, "job_id", InventoryOwnershipService.KIND_JOB);
        return response;
    }

    /** 查询生成任务状态（仅任务归属人）。 */
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<byte[]> jobStatus(@PathVariable String jobId) throws InventoryClientException
    {
        ownership.requireOwner(segment(jobId), InventoryOwnershipService.KIND_JOB);
        return passthrough(client.exchange("GET", "/jobs/" + segment(jobId), null, null, null, false));
    }

    /** 待确认后继续（仅任务归属人）。 */
    @PostMapping("/jobs/{jobId}/continue")
    public ResponseEntity<byte[]> continueJob(@PathVariable String jobId) throws InventoryClientException, IOException
    {
        ownership.requireOwner(segment(jobId), InventoryOwnershipService.KIND_JOB);
        return passthrough(client.exchange("POST", "/jobs/" + segment(jobId) + "/continue", null, null, null, false));
    }

    /** 下载生成结果 ZIP。 */
    @GetMapping("/jobs/{jobId}/download")
    public ResponseEntity<byte[]> downloadJob(@PathVariable String jobId, HttpServletResponse response)
            throws IOException
    {
        ownership.requireOwner(segment(jobId), InventoryOwnershipService.KIND_JOB);
        return download("/jobs/" + segment(jobId) + "/download", response, true);
    }

    // ---------------- 差异比较 ----------------

    /** 提交比对（multipart：comparison_type / previous_file / current_file；Idempotency-Key 必带）。 */
    @PostMapping("/comparisons")
    public ResponseEntity<byte[]> submitComparison(HttpServletRequest request,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        InventoryClient.Result result = client.exchange("POST", "/comparisons", idempotencyKey,
                request.getContentType(), body, false);
        ResponseEntity<byte[]> response = comparisonResponse(result);
        recordOnSuccess(response, result.body, "comparison_id", InventoryOwnershipService.KIND_COMPARISON);
        return response;
    }

    /** 查询比对任务状态（仅任务归属人）。 */
    @GetMapping("/comparisons/{comparisonId}")
    public ResponseEntity<byte[]> comparisonStatus(@PathVariable String comparisonId) throws InventoryClientException
    {
        ownership.requireOwner(segment(comparisonId), InventoryOwnershipService.KIND_COMPARISON);
        return comparisonResponse(client.exchange("GET", "/comparisons/" + segment(comparisonId),
                null, null, null, false));
    }

    /** 下载比对报告。 */
    @GetMapping("/comparisons/{comparisonId}/download")
    public ResponseEntity<byte[]> downloadComparison(@PathVariable String comparisonId, HttpServletResponse response)
            throws IOException
    {
        ownership.requireOwner(segment(comparisonId), InventoryOwnershipService.KIND_COMPARISON);
        return download("/comparisons/" + segment(comparisonId) + "/download", response, false);
    }

    // ---------------- 健康 ----------------

    /** 上游健康检查（含比较队列就绪状态；无归属含义，不校验）。 */
    @GetMapping("/healthz")
    public ResponseEntity<byte[]> health() throws InventoryClientException
    {
        return passthrough(client.exchange("GET", "/healthz", null, null, null, false));
    }

    // ---------------- 归属 ----------------

    /** 上游 2xx 且响应带任务 ID 时登记归属；登记失败按 503 返回（重试沿用幂等键，任务不丢）。 */
    private void recordOnSuccess(ResponseEntity<byte[]> response, byte[] upstreamBody, String idField, String kind)
    {
        if (response.getStatusCode() != HttpStatus.OK && response.getStatusCode() != HttpStatus.CREATED
                && response.getStatusCode() != HttpStatus.ACCEPTED)
        {
            return;
        }
        String taskId = TaskJson.extractId(upstreamBody, idField);
        if (taskId == null)
        {
            throw new InventoryOwnershipException(false, "上游响应缺少 " + idField + "，无法登记任务归属");
        }
        ownership.record(taskId, kind);
    }

    /** 归属异常转 R 形状 JSON（前端信封读 msg）。 */
    @ExceptionHandler(InventoryOwnershipException.class)
    public ResponseEntity<byte[]> onOwnershipError(InventoryOwnershipException error)
    {
        int code = error.isForbidden() ? 403 : 503;
        String payload = "{\"code\":" + code + ",\"msg\":\"" + jsonEscape(error.getMessage()) + "\"}";
        return ResponseEntity.status(error.isForbidden() ? HttpStatus.FORBIDDEN : HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static String jsonEscape(String text)
    {
        if (text == null)
        {
            return "";
        }
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    // ---------------- 内部 ----------------

    private ResponseEntity<byte[]> download(String path, HttpServletResponse response, boolean allowBrowserRedirect)
            throws IOException
    {
        InventoryClient.Result result = client.exchange("GET", path, null, null, null, true);
        if (presignedDownload.writeIfEnabled(result.location, response))
        {
            // 存储文件已通过 Servlet 输出流写出。
            return null;
        }
        return allowBrowserRedirect ? passthrough(result) : comparisonResponse(result);
    }

    private ResponseEntity<byte[]> comparisonResponse(InventoryClient.Result result)
    {
        if (result.location != null)
        {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body("{\"code\":502,\"msg\":\"清册比对服务返回了无法在服务端处理的重定向\"}"
                            .getBytes(StandardCharsets.UTF_8));
        }
        return passthroughDownload(result);
    }

    /** 原样透传（JSON）：状态码 + Content-Type + 字节体。 */
    private ResponseEntity<byte[]> passthrough(InventoryClient.Result result)
    {
        if (result.location != null)
        {
            // 上游对下载返回 302（MinIO 短时地址）：把 Location 交给浏览器
            HttpHeaders headers = new HttpHeaders();
            headers.setLocation(java.net.URI.create(result.location));
            headers.setCacheControl("no-store");
            return new ResponseEntity<>(headers, HttpStatus.FOUND);
        }
        return passthroughDownload(result);
    }

    /** 透传字节体（下载或 JSON）。 */
    private ResponseEntity<byte[]> passthroughDownload(InventoryClient.Result result)
    {
        HttpHeaders headers = new HttpHeaders();
        if (result.contentType != null)
        {
            headers.setContentType(parseMediaType(result.contentType));
        }
        if (result.contentDisposition != null)
        {
            headers.set(HttpHeaders.CONTENT_DISPOSITION, result.contentDisposition);
        }
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(result.body == null ? new byte[0] : result.body, headers,
                HttpStatus.valueOf(result.status == 0 ? 502 : result.status));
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

    /** 路径段只允许 UUID 形状，防止路径穿越。 */
    private static String segment(String id)
    {
        if (id == null || !id.matches("[0-9a-fA-F-]{1,64}"))
        {
            throw new InventoryClientException("BAD_ID", "任务或文件标识非法", null);
        }
        return id;
    }

    /** 读取原始请求体（JSON 或 multipart 原样流；本服务 multipart 解析已关闭）。 */
    private static byte[] readBody(HttpServletRequest request) throws IOException
    {
        try (InputStream in = request.getInputStream())
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1)
            {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }
}
