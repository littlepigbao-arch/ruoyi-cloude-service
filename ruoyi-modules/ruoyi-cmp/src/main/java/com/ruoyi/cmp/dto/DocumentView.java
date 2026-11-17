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
}
