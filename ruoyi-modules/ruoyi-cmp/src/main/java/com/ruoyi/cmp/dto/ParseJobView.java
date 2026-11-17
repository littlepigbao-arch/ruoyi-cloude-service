package com.ruoyi.cmp.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * CMP 任务视图 ParseJobView(cmp)（§6.1）
 *
 * resultAvailable 仅在 §4.3 四条同时成立时为 true（服务端判定，前端不得自行推断）。
 *
 * @author ruoyi
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public class ParseJobView
{
    /** 结果复用指向 */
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

    private String cmpJobId;
    private String documentId;
    private String idempotencyKey;
    private String pythonJobId;
    private String nativeState;
    private String syncState;
    private ResultRef resultRef;
    private String publishedManifestKey;
    private String publishedManifestSha256;
    private boolean resultAvailable;
    private String errorCode;
    private String errorMessage;
    private String createdAt;
    private String updatedAt;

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

    public boolean isResultAvailable()
    {
        return resultAvailable;
    }

    public void setResultAvailable(boolean resultAvailable)
    {
        this.resultAvailable = resultAvailable;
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
}
