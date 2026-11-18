package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.dto.ParseJobCreateRequest;
import com.ruoyi.cmp.dto.ParseJobStatusView;
import com.ruoyi.cmp.dto.ParseJobView;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.python.CmpPythonClient;
import com.ruoyi.cmp.python.CmpPythonException;
import com.ruoyi.cmp.python.PythonJobView;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpIds;
import com.ruoyi.cmp.util.IsoTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.regex.Pattern;

/**
 * 解析任务服务（A4）
 *
 * 先持久化 CMP job 再调 Python；同幂等键重放返回同一 CMP 记录；
 * 上游超时/断网/5xx/协议错误 → syncState=UNKNOWN（不代表任务失败）。
 *
 * @author ruoyi
 */
@Service
public class CmpParseJobService
{
    private static final Logger log = LoggerFactory.getLogger(CmpParseJobService.class);

    /** 幂等键：8-128 [A-Za-z0-9._-] */
    public static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{8,128}$");

    /** 服务端固定解析选项（MVP 标准档，§2.2） */
    private static final String DEFAULT_OPTIONS_JSON =
            "{\"exportProfile\":\"standard\",\"figureRegions\":[],\"pageRenderPages\":[],\"renderDpi\":150}";

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPythonClient pythonClient;
    private final CmpResultService resultService;
    private final CmpProperties props;

    public CmpParseJobService(CmpDocumentMapper documentMapper, CmpParseJobMapper parseJobMapper,
                              CmpPythonClient pythonClient, CmpResultService resultService, CmpProperties props)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.pythonClient = pythonClient;
        this.resultService = resultService;
        this.props = props;
    }

    /**
     * A4 创建（先持久化后调用；任何上游结果均不改写已持久化的 CMP 身份）
     */
    public ParseJobView create(String documentId, ParseJobCreateRequest request) throws CmpException
    {
        if (request == null || request.getIdempotencyKey() == null
                || !IDEMPOTENCY_KEY_PATTERN.matcher(request.getIdempotencyKey()).matches())
        {
            throw CmpException.badRequest("INVALID_IDEMPOTENCY_KEY",
                    "idempotencyKey 必填，8-128 位 [A-Za-z0-9._-]");
        }
        String key = request.getIdempotencyKey();

        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        if (!CmpUploadService.STATUS_STORED.equals(document.getUploadStatus()))
        {
            throw CmpException.conflict("DOCUMENT_NOT_STORED", "文档未成功存储");
        }

        // 幂等重放：同键返回同一 CMP 记录；同键不同文档 → 409
        CmpParseJob existing = parseJobMapper.selectByIdempotencyKey(key);
        if (existing != null)
        {
            if (!existing.getDocumentId().equals(documentId))
            {
                throw CmpException.conflict("IDEMPOTENCY_CONFLICT", "同幂等键已用于其他文档");
            }
            // R1 修复：创建响应曾经丢失（UNKNOWN 且 pythonJobId 为空）时，必须能用**同一个键、
            // 同一份请求体**向 Python 补回任务身份。Python 侧以 Idempotency-Key + body 摘要做
            // 幂等：服务端当时若已建任务，重放返回同一 jobId；若确实没建，则正常新建。
            // 这里不换键、不盲发，也不把本地 UNKNOWN 当成功——只有拿到 2xx+合法视图才写入身份。
            if (needsRecovery(existing))
            {
                recoverBySameIdempotencyKey(existing, document);
            }
            return toView(parseJobMapper.selectByCmpJobId(existing.getCmpJobId()));
        }

        // §5.3-2：先持久化 CMP job
        CmpParseJob job = new CmpParseJob();
        job.setCmpJobId(CmpIds.newCmpJobId());
        job.setDocumentId(documentId);
        job.setParseOptionsJson(DEFAULT_OPTIONS_JSON);
        job.setOptionsSha256(CmpIds.sha256Hex(DEFAULT_OPTIONS_JSON.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        job.setIdempotencyKey(key);
        job.setSyncState("PENDING");
        job.setCreatedAt(new Date());
        job.setUpdatedAt(new Date());
        parseJobMapper.insert(job);

        // 再调 Python
        try
        {
            PythonJobView view = pythonClient.createParseJob(key, buildBody(document, job));
            applySuccess(job, view);
        }
        catch (CmpPythonException e)
        {
            applyUpstreamFailure(job, e);
        }
        return toView(parseJobMapper.selectByCmpJobId(job.getCmpJobId()));
    }

    /**
     * 是否需要同键核对：仅当本地记录尚未获得 Python 任务身份（pythonJobId 为空）时为真。
     * 一旦拿到 jobId，后续状态一律走 GET，不再重放创建。
     */
    boolean needsRecovery(CmpParseJob job)
    {
        return job.getPythonJobId() == null || job.getPythonJobId().trim().isEmpty();
    }

    /**
     * 用同一幂等键与同一请求体向 Python 核对（R1）。有界：单次调用，不循环重试。
     * 成功→补回 pythonJobId 并转 SYNCED；失败→保持/标记 UNKNOWN，绝不伪造成功。
     */
    void recoverBySameIdempotencyKey(CmpParseJob job, CmpDocument document)
    {
        String body = buildBody(document, job);
        try
        {
            PythonJobView view = pythonClient.createParseJob(job.getIdempotencyKey(), body);
            applySuccess(job, view);
            log.info("CMP 幂等恢复成功 cmpJobId={} pythonJobId={}", job.getCmpJobId(), view.getJobId());
        }
        catch (CmpPythonException e)
        {
            applyUpstreamFailure(job, e);
            log.warn("CMP 幂等恢复失败 cmpJobId={} status={} code={}",
                    job.getCmpJobId(), e.getHttpStatus(), e.getErrorCode());
        }
    }

    /**
     * Python 请求体（canonical，同键同体重放判据与 Python 侧一致）
     */
    String buildBody(CmpDocument document, CmpParseJob job)
    {
        ObjectNode source = CanonicalJson.obj();
        source.put("bucket", document.getSourceBucket());
        source.put("objectKey", document.getSourceObjectKey());
        source.put("sha256", document.getSha256());
        ObjectNode body = CanonicalJson.obj();
        body.put("documentId", document.getDocumentId());
        body.set("source", source);
        try
        {
            body.set("parseOptions", CanonicalJson.parseObject(DEFAULT_OPTIONS_JSON));
        }
        catch (Exception e)
        {
            throw new IllegalStateException("固定解析选项非法", e);
        }
        return CanonicalJson.canonical(body);
    }

    /**
     * 2xx + 合法 ParseJobView = SYNCED
     */
    void applySuccess(CmpParseJob job, PythonJobView view)
    {
        job.setPythonJobId(view.getJobId());
        job.setNativeState(view.getState());
        job.setSyncState("SYNCED");
        if (view.getResultRef() != null)
        {
            job.setResultRefJobId(view.getResultRef().getJobId());
            job.setResultRefAttemptNo(view.getResultRef().getAttemptNo());
        }
        else
        {
            job.setResultRefJobId(null);
            job.setResultRefAttemptNo(null);
        }
        job.setResultManifestKey(view.getPublishedManifestKey());
        job.setResultManifestSha256(view.getPublishedManifestSha256());
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setUpdatedAt(new Date());
        parseJobMapper.updateSyncResult(job);
    }

    /**
     * 契约 §5 错误映射；传输层/5xx/协议错误 → UNKNOWN（不改写 native_state）
     */
    void applyUpstreamFailure(CmpParseJob job, CmpPythonException e)
    {
        String mapped;
        boolean unknown = false;
        switch (e.getHttpStatus())
        {
            case 400:
                mapped = "UPSTREAM_REJECTED";
                break;
            case 401:
                mapped = "UPSTREAM_AUTH_FAILED";
                break;
            case 403:
                mapped = "UPSTREAM_REJECTED";
                break;
            case 404:
                mapped = "UPSTREAM_NOT_FOUND";
                break;
            case 409:
                mapped = "UPSTREAM_CONFLICT";
                break;
            case 429:
                mapped = "UPSTREAM_BUSY";
                break;
            case CmpPythonException.STATUS_PROTOCOL:
                mapped = "UPSTREAM_PROTOCOL";
                unknown = true;
                break;
            case CmpPythonException.STATUS_TRANSPORT:
            default:
                if (e.getHttpStatus() >= 500)
                {
                    mapped = "UPSTREAM_UNAVAILABLE";
                }
                else
                {
                    mapped = "UPSTREAM_UNAVAILABLE";
                }
                unknown = true;
                break;
        }
        if (unknown)
        {
            parseJobMapper.updateSyncUnknown(job.getCmpJobId(), mapped, safe(e.getMessage()));
        }
        else
        {
            job.setErrorCode(mapped);
            job.setErrorMessage(safe(e.getMessage()));
            job.setUpdatedAt(new Date());
            parseJobMapper.updateSyncResult(job);
        }
        log.warn("CMP 上游创建失败 cmpJobId={} http={} code={} mapped={} unknown={}",
                job.getCmpJobId(), e.getHttpStatus(), e.getErrorCode(), mapped, unknown);
    }

    private static String safe(String message)
    {
        if (message == null)
        {
            return null;
        }
        // 错误文案脱敏落库（长度兜底）
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    /**
     * ParseJobView(cmp) 组装
     */
    public ParseJobView toView(CmpParseJob job)
    {
        ParseJobView view = new ParseJobView();
        view.setCmpJobId(job.getCmpJobId());
        view.setDocumentId(job.getDocumentId());
        view.setIdempotencyKey(job.getIdempotencyKey());
        view.setPythonJobId(job.getPythonJobId());
        view.setNativeState(job.getNativeState());
        view.setSyncState(job.getSyncState());
        if (job.getResultRefJobId() != null && job.getResultRefAttemptNo() != null)
        {
            view.setResultRef(new ParseJobView.ResultRef(job.getResultRefJobId(), job.getResultRefAttemptNo()));
        }
        view.setPublishedManifestKey(job.getResultManifestKey());
        view.setPublishedManifestSha256(job.getResultManifestSha256());
        view.setErrorCode(job.getErrorCode());
        view.setErrorMessage(job.getErrorMessage());
        view.setCreatedAt(IsoTime.format(job.getCreatedAt()));
        view.setUpdatedAt(IsoTime.format(job.getUpdatedAt()));
        view.setResultAvailable(resultService.isResultAvailable(job));
        return view;
    }

    /**
     * 轻量状态投影（TASK-CMP-STATUS-QUERY-03 §3.2）。
     *
     * **绝不**调用 {@code resultService} 的任何方法：不触发 isResultAvailable / requireVerified，
     * 不读 MinIO、不算 SHA。{@code resultVerification} 固定 NOT_CHECKED，
     * {@code resultAvailable} 固定 false（= 未核验，而非不可用）。
     *
     * @param synced    本次是否成功从 Python 同步到状态
     * @param syncError 同步失败原因（可为 null）；仅用于诊断字段，不落库
     */
    public ParseJobStatusView toStatusView(CmpParseJob job, boolean synced, CmpPythonException syncError)
    {
        ParseJobStatusView view = new ParseJobStatusView();
        view.setCmpJobId(job.getCmpJobId());
        view.setDocumentId(job.getDocumentId());
        view.setIdempotencyKey(job.getIdempotencyKey());
        view.setPythonJobId(job.getPythonJobId());
        view.setNativeState(job.getNativeState());
        view.setSyncState(job.getSyncState());
        if (job.getResultRefJobId() != null && job.getResultRefAttemptNo() != null)
        {
            view.setResultRef(new ParseJobStatusView.ResultRef(
                    job.getResultRefJobId(), job.getResultRefAttemptNo()));
        }
        view.setPublishedManifestKey(job.getResultManifestKey());
        view.setPublishedManifestSha256(job.getResultManifestSha256());
        view.setErrorCode(job.getErrorCode());
        view.setErrorMessage(job.getErrorMessage());
        if (syncError != null)
        {
            view.setUpstreamErrorCode(syncError.getErrorCode());
            view.setUpstreamHttpStatus(syncError.getHttpStatus());
        }
        view.setCreatedAt(IsoTime.format(job.getCreatedAt()));
        view.setUpdatedAt(IsoTime.format(job.getUpdatedAt()));
        // 最近成功同步时间：本次成功同步则以 updatedAt 为准；失败时（未引入新列，
        // 不扩写库）返回 null，由前端按"本次同步失败 + 最后已知状态"呈现，不编造时间。
        view.setLastSyncedAt(synced ? IsoTime.format(job.getUpdatedAt()) : null);
        view.setResultVerification(ParseJobStatusView.VERIFICATION_NOT_CHECKED);
        view.setResultAvailable(Boolean.FALSE);
        return view;
    }
}
