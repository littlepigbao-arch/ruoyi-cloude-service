package com.ruoyi.cmp.domain;

import java.util.Date;

/**
 * CMP 解析任务（cmp_parse_job）
 *
 * CMP 请求与 Python 原生任务的双状态记录；同 idempotency_key 重放返回同一记录。
 *
 * @author ruoyi
 */
public class CmpParseJob
{
    /** 主键 */
    private Long id;

    /** CMP 请求ID cmpj-<32hex>（业务唯一） */
    private String cmpJobId;

    /** 文档ID（逻辑外键 -> cmp_document.document_id） */
    private String documentId;

    /** 规范化解析选项 JSON（服务端固定，MVP 默认标准档） */
    private String parseOptionsJson;

    /** 规范选项 SHA-256 hex */
    private String optionsSha256;

    /** 幂等键（8-128 [A-Za-z0-9._-]，同键重放返回同一 CMP 记录） */
    private String idempotencyKey;

    /** Python 原生任务ID pj-<32hex>；上游 5xx/超时后为 NULL */
    private String pythonJobId;

    /** Python 原生状态（原样保存：QUEUED/RUNNING/WAITING/CANCELLING/SUCCEEDED/FAILED/CANCELLED） */
    private String nativeState;

    /** CMP 同步状态 PENDING / SYNCED / UNKNOWN */
    private String syncState;

    /** 结果 manifest 键（ParseJobView.publishedManifestKey） */
    private String resultManifestKey;

    /** 结果 manifest 字节 SHA-256（publishedManifestSha256） */
    private String resultManifestSha256;

    /** 结果复用 jobId（resultRef.jobId） */
    private String resultRefJobId;

    /** 结果复用 attemptNo（resultRef.attemptNo） */
    private Integer resultRefAttemptNo;

    /** Python error.code 或 CMP 上游码 */
    private String errorCode;

    /** 脱敏错误文案 */
    private String errorMessage;

    /** 创建时间 */
    private Date createdAt;

    /** 更新时间 */
    private Date updatedAt;

    public Long getId()
    {
        return id;
    }

    public void setId(Long id)
    {
        this.id = id;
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

    public String getParseOptionsJson()
    {
        return parseOptionsJson;
    }

    public void setParseOptionsJson(String parseOptionsJson)
    {
        this.parseOptionsJson = parseOptionsJson;
    }

    public String getOptionsSha256()
    {
        return optionsSha256;
    }

    public void setOptionsSha256(String optionsSha256)
    {
        this.optionsSha256 = optionsSha256;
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

    public String getResultManifestKey()
    {
        return resultManifestKey;
    }

    public void setResultManifestKey(String resultManifestKey)
    {
        this.resultManifestKey = resultManifestKey;
    }

    public String getResultManifestSha256()
    {
        return resultManifestSha256;
    }

    public void setResultManifestSha256(String resultManifestSha256)
    {
        this.resultManifestSha256 = resultManifestSha256;
    }

    public String getResultRefJobId()
    {
        return resultRefJobId;
    }

    public void setResultRefJobId(String resultRefJobId)
    {
        this.resultRefJobId = resultRefJobId;
    }

    public Integer getResultRefAttemptNo()
    {
        return resultRefAttemptNo;
    }

    public void setResultRefAttemptNo(Integer resultRefAttemptNo)
    {
        this.resultRefAttemptNo = resultRefAttemptNo;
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

    public Date getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(Date createdAt)
    {
        this.createdAt = createdAt;
    }

    public Date getUpdatedAt()
    {
        return updatedAt;
    }

    public void setUpdatedAt(Date updatedAt)
    {
        this.updatedAt = updatedAt;
    }
}
