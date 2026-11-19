package com.ruoyi.cmp.dto;

/**
 * 文档视图（A1/A2/A3）
 *
 * @author ruoyi
 */
public class DocumentView
{
    private String documentId;
    private String displayName;
    private String sourceBucket;
    private String sourceObjectKey;
    private Long sizeBytes;
    private String sha256;
    private String uploadStatus;
    private String createdAt;
    /**
     * TASK-CMP-UX-IMPORT-02 §7：列表摘要中的最新任务信息（可选）。
     *
     * 列表只做**批量只读摘要**，不做全量结果核验，因此 {@code verified} 恒为 false，
     * 前端必须显示"待核验"，不得仅凭引用字段存在就当作可填充。
     */
    private java.util.Map<String, Object> latestJob;

    public DocumentView()
    {
    }

    public DocumentView(String documentId, String displayName, String sourceBucket, String sourceObjectKey,
                        Long sizeBytes, String sha256, String uploadStatus, String createdAt)
    {
        this.documentId = documentId;
        this.displayName = displayName;
        this.sourceBucket = sourceBucket;
        this.sourceObjectKey = sourceObjectKey;
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.uploadStatus = uploadStatus;
        this.createdAt = createdAt;
    }

    public String getDocumentId()
    {
        return documentId;
    }

    public void setDocumentId(String documentId)
    {
        this.documentId = documentId;
    }

    public String getDisplayName()
    {
        return displayName;
    }

    public void setDisplayName(String displayName)
    {
        this.displayName = displayName;
    }

    public String getSourceBucket()
    {
        return sourceBucket;
    }

    public void setSourceBucket(String sourceBucket)
    {
        this.sourceBucket = sourceBucket;
    }

    public String getSourceObjectKey()
    {
        return sourceObjectKey;
    }

    public void setSourceObjectKey(String sourceObjectKey)
    {
        this.sourceObjectKey = sourceObjectKey;
    }

    public Long getSizeBytes()
    {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes)
    {
        this.sizeBytes = sizeBytes;
    }

    public String getSha256()
    {
        return sha256;
    }

    public void setSha256(String sha256)
    {
        this.sha256 = sha256;
    }

    public String getUploadStatus()
    {
        return uploadStatus;
    }

    public void setUploadStatus(String uploadStatus)
    {
        this.uploadStatus = uploadStatus;
    }

    public String getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(String createdAt)
    {
        this.createdAt = createdAt;
    }

    public java.util.Map<String, Object> getLatestJob()
    {
        return latestJob;
    }

    public void setLatestJob(java.util.Map<String, Object> latestJob)
    {
        this.latestJob = latestJob;
    }
}
