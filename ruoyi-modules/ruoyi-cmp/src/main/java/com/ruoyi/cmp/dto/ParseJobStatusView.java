package com.ruoyi.cmp.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 任务**轻量状态投影**（TASK-CMP-STATUS-QUERY-03 §3.2，`GET /parse-jobs/{cmpJobId}?view=status`）。
 *
 * 与 {@link ParseJobView} 的区别：
 * <ul>
 *   <li>不调用 {@code CmpResultService.isResultAvailable}，因此**不读 MinIO、不算 SHA**，
 *       只做数据库投影（可含一次有界的 Python 状态同步）；</li>
 *   <li>{@code resultAvailable} **恒为 false**：它只代表"本投影未做结果核验"，
 *       不是"核验失败/不可用"，前端不得据此升级为可用或降级为失败；</li>
 *   <li>{@code resultVerification=NOT_CHECKED} 显式标明无核验结论。</li>
 * </ul>
 * 结果可用性只能由完整模式（缺省 / {@code view=full}）或结构/预览等真实核验路径得出。
 *
 * @author ruoyi
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public class ParseJobStatusView
{
    /** 本投影未做结果核验（恒为该值） */
    public static final String VERIFICATION_NOT_CHECKED = "NOT_CHECKED";

    private String cmpJobId;
    private String documentId;
    private String idempotencyKey;
    private String pythonJobId;
    private String nativeState;
    private String syncState;
    private ResultRef resultRef;
    private String publishedManifestKey;
    private String publishedManifestSha256;
    private String errorCode;
    private String errorMessage;
    /** 原始上游错误码（Python error.code，未映射前），便于定位故障层 */
    private String upstreamErrorCode;
    /** 上游 HTTP 状态（0=无响应；-1=协议错误；-2=连接失败/超时） */
    private Integer upstreamHttpStatus;
    /** 最近一次同步**成功**的时间（ISO-8601）；失败时保留上一次成功值 */
    private String lastSyncedAt;
    private String createdAt;
    private String updatedAt;
    private String resultVerification = VERIFICATION_NOT_CHECKED;
    private Boolean resultAvailable = Boolean.FALSE;

    /** 结果引用（与完整视图同形，便于前端统一取身份） */
    public static class ResultRef
    {
        private String jobId;
        private Integer attemptNo;

        public ResultRef()
        {
        }

        public ResultRef(String jobId, Integer attemptNo)
        {
            this.jobId = jobId;
            this.attemptNo = attemptNo;
        }

        public String getJobId()
        {
            return jobId;
        }

        public void setJobId(String jobId)
        {
            this.jobId = jobId;
        }

        public Integer getAttemptNo()
        {
            return attemptNo;
        }

        public void setAttemptNo(Integer attemptNo)
        {
            this.attemptNo = attemptNo;
        }
    }

    public String getCmpJobId()
    {
        return cmpJobId;
    }

    public void setCmpJobId(String cmpJobId)
    {
        this.cmpJobId = cmpJobId;
    }

    public String getDocumentId()
    {
        return documentId;
    }

    public void setDocumentId(String documentId)
    {
        this.documentId = documentId;
    }

    public String getIdempotencyKey()
    {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey)
    {
        this.idempotencyKey = idempotencyKey;
    }

    public String getPythonJobId()
    {
        return pythonJobId;
    }

    public void setPythonJobId(String pythonJobId)
    {
        this.pythonJobId = pythonJobId;
    }

    public String getNativeState()
    {
        return nativeState;
    }

    public void setNativeState(String nativeState)
    {
        this.nativeState = nativeState;
    }

    public String getSyncState()
    {
        return syncState;
    }

    public void setSyncState(String syncState)
    {
        this.syncState = syncState;
    }

    public ResultRef getResultRef()
    {
        return resultRef;
    }

    public void setResultRef(ResultRef resultRef)
    {
        this.resultRef = resultRef;
    }

    public String getPublishedManifestKey()
    {
        return publishedManifestKey;
    }

    public void setPublishedManifestKey(String publishedManifestKey)
    {
        this.publishedManifestKey = publishedManifestKey;
    }

    public String getPublishedManifestSha256()
    {
        return publishedManifestSha256;
    }

    public void setPublishedManifestSha256(String publishedManifestSha256)
    {
        this.publishedManifestSha256 = publishedManifestSha256;
    }

    public String getErrorCode()
    {
        return errorCode;
    }

    public void setErrorCode(String errorCode)
    {
        this.errorCode = errorCode;
    }

    public String getErrorMessage()
    {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage)
    {
        this.errorMessage = errorMessage;
    }

    public String getUpstreamErrorCode()
    {
        return upstreamErrorCode;
    }

    public void setUpstreamErrorCode(String upstreamErrorCode)
    {
        this.upstreamErrorCode = upstreamErrorCode;
    }

    public Integer getUpstreamHttpStatus()
    {
        return upstreamHttpStatus;
    }

    public void setUpstreamHttpStatus(Integer upstreamHttpStatus)
    {
        this.upstreamHttpStatus = upstreamHttpStatus;
    }

    public String getLastSyncedAt()
    {
        return lastSyncedAt;
    }

    public void setLastSyncedAt(String lastSyncedAt)
    {
        this.lastSyncedAt = lastSyncedAt;
    }

    public String getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(String createdAt)
    {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt()
    {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt)
    {
        this.updatedAt = updatedAt;
    }

    public String getResultVerification()
    {
        return resultVerification;
    }

    public void setResultVerification(String resultVerification)
    {
        this.resultVerification = resultVerification;
    }

    public Boolean getResultAvailable()
    {
        return resultAvailable;
    }

    public void setResultAvailable(Boolean resultAvailable)
    {
        this.resultAvailable = resultAvailable;
    }
}
