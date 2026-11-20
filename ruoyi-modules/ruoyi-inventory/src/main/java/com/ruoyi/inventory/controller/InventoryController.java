package com.ruoyi.inventory.controller;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import javax.servlet.http.HttpServletRequest;
import com.ruoyi.inventory.client.InventoryClient;
import com.ruoyi.inventory.client.InventoryClientException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 单机清册对外 API（转发内网 8848 清册 Python 服务）
 *
 * 服务内路由 /api/v1/inventory/**（网关 /inventory/api/v1/inventory/** StripPrefix=1）。
 * 与前端 URL（baseURL /dev-api/inventory + /jobs 等）一致：剥掉 /dev-api/inventory 后直接落在本服务。
 * 上游响应原样透传（8848 返回的 JSON 形状由前端解析；错误体同样是原样透传的可读文本）。
 *
 * 前端路径映射（前端 baseURL /prod-api/inventory，URL 即 /jobs 等，无 /v1）：
 *   POST /references                  → 上游 /api/v1/inventory/references
 *   POST /jobs                        → 上游 /api/v1/inventory/jobs
 *   GET  /jobs/{jobId}                → 上游 /api/v1/inventory/jobs/{jobId}
 *   POST /jobs/{jobId}/continue       → 上游 /api/v1/inventory/jobs/{jobId}/continue
 *   GET  /jobs/{jobId}/download       → 上游 /api/v1/inventory/jobs/{jobId}/download
 *   POST /comparisons                 → 上游 /api/v1/inventory/comparisons
 *   GET  /comparisons/{id}            → 上游 /api/v1/inventory/comparisons/{id}
 *   GET  /comparisons/{id}/download   → 上游 /api/v1/inventory/comparisons/{id}/download
 *   GET  /healthz                     → 上游 /api/v1/inventory/healthz
 *
 * @author ruoyi
 */
@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController
{
    private final InventoryClient client;

    public InventoryController(InventoryClient client)
    {
        this.client = client;
    }

    // ---------------- 生成 ----------------

    /** 上传参考软件清册（单文件 XLSX，32 MiB 上限由上游强制）。multipart 原样透传。 */
    @PostMapping("/references")
    public ResponseEntity<byte[]> uploadReference(HttpServletRequest request)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        return passthrough(client.exchange("POST", "/references", null,
                request.getContentType(), body, false));
    }

    /** 提交生成任务（Idempotency-Key 必带，重复提交沿用原键）。 */
    @PostMapping("/jobs")
    public ResponseEntity<byte[]> submitJob(HttpServletRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        return passthrough(client.exchange("POST", "/jobs", idempotencyKey,
                request.getContentType(), body, false));
    }

    /** 查询生成任务状态。 */
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<byte[]> jobStatus(@PathVariable String jobId) throws InventoryClientException
    {
        return passthrough(client.exchange("GET", "/jobs/" + segment(jobId), null, null, null, false));
    }

    /** 待确认后继续。 */
    @PostMapping("/jobs/{jobId}/continue")
    public ResponseEntity<byte[]> continueJob(@PathVariable String jobId) throws InventoryClientException, IOException
    {
        return passthrough(client.exchange("POST", "/jobs/" + segment(jobId) + "/continue", null, null, null, false));
    }

    /** 下载生成结果 ZIP（兼容上游 302 短时地址与 200 直传）。 */
    @GetMapping("/jobs/{jobId}/download")
    public ResponseEntity<byte[]> downloadJob(@PathVariable String jobId) throws InventoryClientException
    {
        return passthroughDownload(client.exchange("GET", "/jobs/" + segment(jobId) + "/download", null, null, null, true));
    }

    // ---------------- 差异比较 ----------------

    /** 提交比对（multipart：comparison_type / previous_file / current_file；Idempotency-Key 必带）。 */
    @PostMapping("/comparisons")
    public ResponseEntity<byte[]> submitComparison(HttpServletRequest request,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey)
            throws InventoryClientException, IOException
    {
        byte[] body = readBody(request);
        return passthrough(client.exchange("POST", "/comparisons", idempotencyKey,
                request.getContentType(), body, false));
    }

    /** 查询比对任务状态。 */
    @GetMapping("/comparisons/{comparisonId}")
    public ResponseEntity<byte[]> comparisonStatus(@PathVariable String comparisonId) throws InventoryClientException
    {
        return passthrough(client.exchange("GET", "/comparisons/" + segment(comparisonId), null, null, null, false));
    }

    /** 下载比对报告。 */
    @GetMapping("/comparisons/{comparisonId}/download")
    public ResponseEntity<byte[]> downloadComparison(@PathVariable String comparisonId) throws InventoryClientException
    {
        return passthroughDownload(
                client.exchange("GET", "/comparisons/" + segment(comparisonId) + "/download", null, null, null, true));
    }

    // ---------------- 健康 ----------------

    /** 上游健康检查（含比较队列就绪状态）。 */
    @GetMapping("/healthz")
    public ResponseEntity<byte[]> health() throws InventoryClientException
    {
        return passthrough(client.exchange("GET", "/healthz", null, null, null, false));
    }

    // ---------------- 内部 ----------------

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

    /** 读取原始请求体（JSON 或 multipart 原样流）。 */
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
