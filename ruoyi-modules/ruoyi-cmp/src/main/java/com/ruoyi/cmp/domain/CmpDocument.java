package com.ruoyi.cmp.domain;

import java.util.Date;

/**
 * CMP 文档（cmp_document）
 *
 * 一上传一不可变记录；源键恒为 cmp-mvp-<32hex>/source.pdf。
 *
 * @author ruoyi
 */
public class CmpDocument
{
    /** 主键 */
    private Long id;

    /** 文档ID cmp-mvp-<32hex>（业务唯一） */
    private String documentId;

    /** 原文件名（仅展示，不参与键） */
    private String displayName;

    /** 源桶（服务端配置，前端不可传） */
    private String sourceBucket;

    /** 源对象键（全局唯一，恒为 documentId/source.pdf） */
    private String sourceObjectKey;

    /** 字节数（上传流式实算） */
    private Long sizeBytes;

    /** SHA-256 hex（上传流式实算） */
    private String sha256;

    /** 上传状态 STORED / FAILED（失败残留不删） */
    private String uploadStatus;

    /** 创建时间 */
    private Date createdAt;

    public Long getId()
    {
        return id;
    }

    public void setId(Long id)
    {
        this.id = id;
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

    public Date getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(Date createdAt)
    {
        this.createdAt = createdAt;
    }
}
