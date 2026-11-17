package com.ruoyi.cmp.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.DocumentView;
import com.ruoyi.cmp.dto.ParseJobCreateRequest;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.StructureResponse;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.service.CmpAssetService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpQueryService;
import com.ruoyi.cmp.service.CmpResultService;
import com.ruoyi.cmp.service.CmpUploadService;
import com.ruoyi.common.core.domain.R;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CMP 对外 API（契约 §6 表 A1-A9 / B1-B3）
 *
 * 服务内路由 /v1/**（网关 /cmp/v1/** StripPrefix=1）。
 * JSON 端点统一 R 形状；文件端点字节流不套 JSON。
 *
 * @author ruoyi
 */
@RestController
@RequestMapping("/v1")
public class CmpController
{
    private final CmpUploadService uploadService;
    private final CmpParseJobService parseJobService;
    private final CmpQueryService queryService;
    private final CmpResultService resultService;
    private final CmpPropertyValueService propertyValueService;
    private final CmpAssetService assetService;
    private final CmpDocumentMapper documentMapper;

    public CmpController(CmpUploadService uploadService, CmpParseJobService parseJobService,
                         CmpQueryService queryService, CmpResultService resultService,
                         CmpPropertyValueService propertyValueService, CmpAssetService assetService,
                         CmpDocumentMapper documentMapper)
    {
        this.uploadService = uploadService;
        this.parseJobService = parseJobService;
        this.queryService = queryService;
        this.resultService = resultService;
        this.propertyValueService = propertyValueService;
        this.assetService = assetService;
        this.documentMapper = documentMapper;
    }

    // ---------------- A1-A3 文档 ----------------

    /** A1 上传 */
    @PostMapping("/documents")
    public ResponseEntity<R<?>> upload(@RequestParam("file") MultipartFile file,
                                       @RequestParam(value = "displayName", required = false) String displayName)
            throws CmpException
    {
        DocumentView view = uploadService.upload(file, displayName);
        return ResponseEntity.status(HttpStatus.CREATED).body(R.ok(view));
    }

    /** A2 文档分页列表 */
    @GetMapping("/documents")
    public R<?> listDocuments(@RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
                              @RequestParam(value = "pageSize", defaultValue = "20") int pageSize)
            throws CmpException
    {
        if (pageNum < 1 || pageSize < 1 || pageSize > 200)
        {
            throw CmpException.badRequest("INVALID_PAGE", "分页参数非法");
        }
        int offset = (pageNum - 1) * pageSize;
        List<CmpDocument> rows = documentMapper.selectPage(offset, pageSize);
        long total = documentMapper.countAll();
        java.util.List<DocumentView> views = new java.util.ArrayList<>();
        for (CmpDocument row : rows)
        {
            views.add(CmpUploadService.toView(row));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", total);
        data.put("rows", views);
        return R.ok(data);
    }

    /** A3 文档详情（含 latestJob） */
    @GetMapping("/documents/{documentId}")
    public R<?> getDocument(@PathVariable("documentId") String documentId) throws CmpException
    {
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        CmpParseJob latest = resultService.latestJob(documentId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("document", CmpUploadService.toView(document));
        data.put("latestJob", latest == null ? null : parseJobService.toView(latest));
        return R.ok(data);
    }

    // ---------------- A4-A6 解析任务 ----------------

    /** A4 创建解析任务（幂等） */
    @PostMapping("/documents/{documentId}/parse-jobs")
    public ResponseEntity<R<?>> createParseJob(@PathVariable("documentId") String documentId,
                                               @RequestBody ParseJobCreateRequest request) throws CmpException
    {
        ParseJobView view = parseJobService.create(documentId, request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(R.ok(view));
    }

    /** A5 任务查询 */
    @GetMapping("/parse-jobs/{cmpJobId}")
    public R<?> getParseJob(@PathVariable("cmpJobId") String cmpJobId) throws CmpException
    {
        return R.ok(queryService.get(cmpJobId));
    }

    /** A6 任务取消 */
    @PostMapping("/parse-jobs/{cmpJobId}/cancel")
    public R<?> cancelParseJob(@PathVariable("cmpJobId") String cmpJobId) throws CmpException
    {
        return R.ok(queryService.cancel(cmpJobId));
    }

    // ---------------- A7-A9 结果/资产/源 ----------------

    /** A7 结构（manifest 核验通过后返回） */
    @GetMapping("/documents/{documentId}/structure")
    public R<?> structure(@PathVariable("documentId") String documentId) throws CmpException
    {
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        StructureResponse response = new StructureResponse(
                verified.getStructure(),
                new StructureResponse.ManifestRef(
                        verified.getJob().getResultManifestKey(),
                        verified.getJob().getResultManifestSha256()),
                verified.getStructure().path("warnings"));
        return R.ok(response);
    }

    /** A8 资产字节流 */
    @GetMapping("/documents/{documentId}/assets/{assetId}")
    public ResponseEntity<byte[]> asset(@PathVariable("documentId") String documentId,
                                        @PathVariable("assetId") String assetId) throws CmpException
    {
        CmpAssetService.FileBytes file = assetService.asset(documentId, assetId);
        String contentType = assetService.assetContentType(documentId, assetId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(contentType))
                .contentLength(file.getBody().length)
                .body(file.getBody());
    }

    /** A9 源文件字节流（Range 支持） */
    @GetMapping("/documents/{documentId}/source")
    public ResponseEntity<byte[]> source(@PathVariable("documentId") String documentId,
                                         @RequestHeader(value = "Range", required = false) String rangeHeader)
            throws CmpException
    {
        CmpAssetService.FileBytes file = assetService.source(documentId, rangeHeader);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        if (file.isPartial())
        {
            headers.set(HttpHeaders.CONTENT_RANGE,
                    "bytes " + file.getRangeStart() + "-" + file.getRangeEnd() + "/" + file.getTotalSize());
        }
        headers.setContentType(MediaType.parseMediaType(CmpAssetService.contentTypeByKey(".pdf")));
        headers.setContentLength(file.getBody().length);
        return ResponseEntity.status(file.getHttpStatus()).headers(headers).body(file.getBody());
    }

    // ---------------- B1-B3 属性值 ----------------

    /** B1 属性值预览 */
    @PostMapping("/documents/{documentId}/property-values/preview")
    public R<?> previewPropertyValues(@PathVariable("documentId") String documentId,
                                      @RequestBody PropertyValueRequest request) throws CmpException
    {
        ObjectNode preview = propertyValueService.preview(documentId, request);
        return R.ok(preview);
    }

    /** B2 属性值保存 */
    @PostMapping("/documents/{documentId}/property-values")
    public ResponseEntity<R<?>> savePropertyValues(@PathVariable("documentId") String documentId,
                                                   @RequestBody PropertyValueRequest request) throws CmpException
    {
        PropertyValueView view = propertyValueService.save(documentId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(R.ok(view));
    }

    /** B3 属性值版本列表 */
    @GetMapping("/documents/{documentId}/property-values")
    public R<?> listPropertyValues(@PathVariable("documentId") String documentId,
                                   @RequestParam("businessObjectId") String businessObjectId,
                                   @RequestParam("propertyId") String propertyId,
                                   @RequestParam(value = "version", required = false) Integer version)
            throws CmpException
    {
        return R.ok(propertyValueService.list(documentId, businessObjectId, propertyId, version));
    }

    // ---------------- 统一异常映射 ----------------

    /** 业务异常 → R JSON + 对应 HTTP 状态 */
    @org.springframework.web.bind.annotation.ExceptionHandler(CmpException.class)
    public ResponseEntity<R<?>> handleCmpException(CmpException e)
    {
        return ResponseEntity.status(e.getHttpStatus())
                .body(R.fail(e.getHttpStatus(), e.getErrorCode() + ": " + e.getMessage()));
    }

    /** 请求体不可解析等 → 400 */
    @org.springframework.web.bind.annotation.ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<R<?>> handleUnreadable(org.springframework.http.converter.HttpMessageNotReadableException e)
    {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(R.fail(400, "INVALID_ARGUMENT: 请求体不可解析"));
    }

    /** 缺少 multipart 参数等 → 400 */
    @org.springframework.web.bind.annotation.ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<R<?>> handleMissingParam(org.springframework.web.bind.MissingServletRequestParameterException e)
    {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(R.fail(400, "INVALID_ARGUMENT: 缺少参数 " + e.getParameterName()));
    }

    /** 非法参数 → 400 */
    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<R<?>> handleIllegalArgument(IllegalArgumentException e)
    {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(R.fail(400, "INVALID_ARGUMENT: " + e.getMessage()));
    }
}
