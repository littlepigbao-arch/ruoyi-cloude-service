package com.ruoyi.cmp.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.DocumentView;
import com.ruoyi.cmp.dto.AiFillPreviewRequest;
import com.ruoyi.cmp.dto.ParseJobCreateRequest;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.dto.StructureResponse;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.service.CmpAiFillService;
import com.ruoyi.cmp.service.CmpAssetService;
import com.ruoyi.cmp.service.CmpException;
import com.ruoyi.cmp.service.CmpParseJobService;
import com.ruoyi.cmp.service.CmpPropertyValueService;
import com.ruoyi.cmp.service.CmpRequirementDocumentSummaryService;
import com.ruoyi.cmp.service.CmpRequirementOverviewService;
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
    private final CmpRequirementOverviewService requirementOverviewService;
    private final CmpRequirementDocumentSummaryService documentSummaryService;
    private final CmpDocumentMapper documentMapper;

    public CmpController(CmpUploadService uploadService, CmpParseJobService parseJobService,
                         CmpQueryService queryService, CmpResultService resultService,
                         CmpPropertyValueService propertyValueService, CmpAssetService assetService,
                         CmpRequirementOverviewService requirementOverviewService,
                         CmpRequirementDocumentSummaryService documentSummaryService,
                         CmpDocumentMapper documentMapper)
    {
        this.uploadService = uploadService;
        this.parseJobService = parseJobService;
        this.queryService = queryService;
        this.resultService = resultService;
        this.propertyValueService = propertyValueService;
        this.assetService = assetService;
        this.requirementOverviewService = requirementOverviewService;
        this.documentSummaryService = documentSummaryService;
        this.documentMapper = documentMapper;
    }

    /** AI 填充预览服务（TASK-CMP-AI-FILL-05）；可选依赖，测试可缺省。 */
    private CmpAiFillService aiFillService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAiFillService(CmpAiFillService aiFillService)
    {
        this.aiFillService = aiFillService;
    }

    /** 填充工作台只读视图（FW03）；可选依赖，测试可缺省。 */
    private com.ruoyi.cmp.service.CmpFillWorkspaceService fillWorkspaceService;
    /** 填充批量保存（FW04）。 */
    private com.ruoyi.cmp.service.CmpFillSaveService fillSaveService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFillWorkspaceService(com.ruoyi.cmp.service.CmpFillWorkspaceService service)
    {
        this.fillWorkspaceService = service;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFillSaveService(com.ruoyi.cmp.service.CmpFillSaveService service)
    {
        this.fillSaveService = service;
    }

    // ---------------- 填充工作台（TASK-CMP-FILL-WORKSPACE-07） ----------------

    /**
     * 整体填充结果（契约 §4）：源树 + 正式树（63 目标）+ 覆盖统计 + 扁平索引。
     * 只读；不写库、不触对象存储。
     */
    @GetMapping("/documents/{documentId}/fill-workspace")
    public R<?> fillWorkspace(@PathVariable("documentId") String documentId) throws CmpException
    {
        if (fillWorkspaceService == null)
        {
            throw new CmpException(501, "FILL_WORKSPACE", "填充工作台服务未装配");
        }
        return R.ok(fillWorkspaceService.workspace(documentId));
    }

    /** 目标内容汇总（契约 §4.2）：直接关联 + 下属叶子，同块只出现一次。 */
    @GetMapping("/documents/{documentId}/fill-targets/{propertyId}/content")
    public R<?> fillTargetContent(@PathVariable("documentId") String documentId,
                                  @PathVariable("propertyId") String propertyId) throws CmpException
    {
        if (fillWorkspaceService == null)
        {
            throw new CmpException(501, "FILL_WORKSPACE", "填充工作台服务未装配");
        }
        return R.ok(fillWorkspaceService.targetContent(documentId, propertyId));
    }

    /** 批量保存（契约 §5）：operationId 幂等；逐项 SAVED/UNCHANGED/CONFLICT/FAILED/UNKNOWN。 */
    @PostMapping("/documents/{documentId}/fill-workspace/save")
    public R<?> fillWorkspaceSave(@PathVariable("documentId") String documentId,
                                  @RequestBody ObjectNode request) throws CmpException
    {
        if (fillSaveService == null)
        {
            throw new CmpException(501, "FILL_WORKSPACE", "填充保存服务未装配");
        }
        return R.ok(fillSaveService.save(documentId, request));
    }

    /** 已存操作回执（AC19：响应丢失后刷新核对）。 */
    @GetMapping("/documents/{documentId}/fill-operations/{operationId}")
    public R<?> fillOperation(@PathVariable("documentId") String documentId,
                              @PathVariable("operationId") String operationId) throws CmpException
    {
        if (fillSaveService == null)
        {
            throw new CmpException(501, "FILL_WORKSPACE", "填充保存服务未装配");
        }
        return R.ok(fillSaveService.operation(documentId, operationId));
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
        // TASK-CMP-UX-IMPORT-02 §6.3：一次批量查询补每行最新任务摘要。
        // 只读数据库，不逐行调用 Python/MinIO，也不走含全资产核验的 toView。
        documentSummaryService.attachLatestJobs(views);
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

    /** 轻量状态投影标识（TASK-CMP-STATUS-QUERY-03 §3.2） */
    public static final String VIEW_STATUS = "status";

    /** 完整查询标识（缺省等价） */
    public static final String VIEW_FULL = "full";

    /**
     * A5 任务查询。
     *
     * <ul>
     *   <li>缺省 / {@code view=full}：既有完整契约（含完整结果核验），语义不变；</li>
     *   <li>{@code view=status}：轻量状态投影，不读 MinIO、不做结果核验；</li>
     *   <li>其他值：受控拒绝（400 INVALID_VIEW），绝不静默落到另一端。</li>
     * </ul>
     * 两种模式都只读：不创建/取消/重试任务，不写业务结果。
     */
    @GetMapping("/parse-jobs/{cmpJobId}")
    public R<?> getParseJob(@PathVariable("cmpJobId") String cmpJobId,
                            @RequestParam(value = "view", required = false) String view) throws CmpException
    {
        if (VIEW_STATUS.equals(normalizeView(view)))
        {
            return R.ok(queryService.getStatus(cmpJobId));
        }
        return R.ok(queryService.get(cmpJobId));
    }

    /**
     * view 参数规范化：null/空白 → full；full/status 原样；其他 → 400 INVALID_VIEW。
     * 不做"猜测式"归一（如 sta/fullx 一律拒绝），避免前端拼错时悄悄落到昂贵或廉价的另一端。
     */
    public static String normalizeView(String view) throws CmpException
    {
        if (view == null)
        {
            return VIEW_FULL;
        }
        String trimmed = view.trim();
        if (trimmed.isEmpty())
        {
            return VIEW_FULL;
        }
        if (VIEW_FULL.equals(trimmed) || VIEW_STATUS.equals(trimmed))
        {
            return trimmed;
        }
        throw CmpException.badRequest("INVALID_VIEW", "view 仅支持 full 或 status");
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
        // §5：返回服务端核验的结果身份，前端保存时原样带回
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(verified.getJob().getResultRefJobId());
        identity.setAttemptNo(verified.getJob().getResultRefAttemptNo());
        identity.setManifestSha256(verified.getJob().getResultManifestSha256());
        identity.setCmpJobId(verified.getJob().getCmpJobId());
        StructureResponse response = new StructureResponse(
                verified.getStructure(),
                new StructureResponse.ManifestRef(
                        verified.getJob().getResultManifestKey(),
                        verified.getJob().getResultManifestSha256()),
                verified.getStructure().path("warnings"),
                identity);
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

    // ---------------- 正式条目目录 / 概览 / 历史（TASK-CMP-ITEMS-01 §7） ----------------

    /** 目录：版本、来源摘要、9 类 54 项；不含文档业务对象 ID */
    @GetMapping("/requirement-catalog")
    public R<?> requirementCatalog() throws CmpException
    {
        return R.ok(requirementOverviewService.catalog());
    }

    /** 文档概览：一次返回 54 项最新值摘要、状态、当前结果身份与 N/54 */
    @GetMapping("/documents/{documentId}/requirement-values")
    public R<?> requirementValues(@PathVariable("documentId") String documentId) throws CmpException
    {
        return R.ok(requirementOverviewService.overview(documentId));
    }

    /**
     * 可用内容/占用（TASK-CMP-UX-IMPORT-02 §6.1）：一次返回当前结果身份与已用块/所有者摘要。
     *
     * 只读：不创建解析、不保存条目、不改占用。占用只查数据库，不做对象核验。
     */
    @GetMapping("/documents/{documentId}/content-usage")
    public R<?> contentUsage(@PathVariable("documentId") String documentId) throws CmpException
    {
        return R.ok(requirementOverviewService.contentUsage(documentId));
    }

    /**
     * AI 填充预览（TASK-CMP-AI-FILL-05）：构建两棵树 → AI 匹配 → 校验归并。
     * AI 未配置或失败时整次失败（AI_FILL_*），人工填充入口不受影响。
     */
    @PostMapping("/documents/{documentId}/ai-fill/preview")
    public R<?> aiFillPreview(@PathVariable("documentId") String documentId,
                              @RequestBody AiFillPreviewRequest request) throws CmpException
    {
        if (aiFillService == null)
        {
            throw new CmpException(501, CmpAiFillService.AI_FILL, "AI 填充服务未装配");
        }
        return R.ok(aiFillService.preview(documentId, request));
    }

    /** 精确版本（含 v1 只读兼容）；行内 documentId 必须与路由全等 */
    @GetMapping("/documents/{documentId}/property-values/{valueId}")
    public R<?> exactPropertyValue(@PathVariable("documentId") String documentId,
                                   @PathVariable("valueId") Long valueId) throws CmpException
    {
        return R.ok(requirementOverviewService.exactValue(documentId, valueId));
    }

    /**
     * 预览同版本资产（复核 P1-2(3)）：必须携带预览响应里的 resultIdentity。
     * 缺参或身份不再是当前可定位结果时明确拒绝，不回落到最新资产。
     */
    @GetMapping("/documents/{documentId}/result-assets/{assetId}")
    public ResponseEntity<byte[]> resultAsset(@PathVariable("documentId") String documentId,
                                              @PathVariable("assetId") String assetId,
                                              @RequestParam("jobId") String jobId,
                                              @RequestParam("attemptNo") Integer attemptNo,
                                              @RequestParam("manifestSha256") String manifestSha256)
            throws CmpException
    {
        CmpAssetService.FileBytes file =
                assetService.assetOfIdentity(documentId, jobId, attemptNo, manifestSha256, assetId);
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        headers.setContentType(MediaType.parseMediaType(
                CmpAssetService.contentTypeByKey(assetId.toLowerCase())));
        headers.setContentLength(file.getBody().length);
        return ResponseEntity.status(file.getHttpStatus()).headers(headers).body(file.getBody());
    }

    /** 历史资产：只读该保存值对应版本的受控资产（不接受任意桶/键） */
    @GetMapping("/documents/{documentId}/property-values/{valueId}/assets/{assetId}")
    public ResponseEntity<byte[]> historyAsset(@PathVariable("documentId") String documentId,
                                               @PathVariable("valueId") Long valueId,
                                               @PathVariable("assetId") String assetId)
            throws CmpException
    {
        CmpAssetService.FileBytes file = assetService.assetOfValue(documentId, valueId, assetId);
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        headers.setContentType(MediaType.parseMediaType(
                CmpAssetService.contentTypeByKey(assetId.toLowerCase())));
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

    /** 业务异常 → R JSON + 对应 HTTP 状态。
     *
     * TASK-CMP-UX-IMPORT-02：占用冲突等异常可携带结构化附加信息（冲突块与所有者），
     * 放在 data 中供页面定位；msg 仍以机器码前缀开头，前端错误分类逻辑不变。 */
    @org.springframework.web.bind.annotation.ExceptionHandler(CmpException.class)
    public ResponseEntity<R<?>> handleCmpException(CmpException e)
    {
        R<Object> body = R.fail(e.getHttpStatus(), e.getErrorCode() + ": " + e.getMessage());
        if (e.getData() != null)
        {
            body.setData(e.getData());
        }
        return ResponseEntity.status(e.getHttpStatus()).body(body);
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
