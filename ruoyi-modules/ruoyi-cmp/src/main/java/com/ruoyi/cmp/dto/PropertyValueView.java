package com.ruoyi.cmp.dto;

import java.util.List;

/**
 * 属性值视图（B2/B3）
 *
 * @author ruoyi
 */
public class PropertyValueView
{
    /** 结果身份 */
    public static class ResultIdentity
    {
        private String jobId;
        private Integer attemptNo;
        private String manifestSha256;

        public ResultIdentity()
        {
        }

        public ResultIdentity(String jobId, Integer attemptNo, String manifestSha256)
        {
            this.jobId = jobId;
            this.attemptNo = attemptNo;
            this.manifestSha256 = manifestSha256;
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

        public String getManifestSha256()
        {
            return manifestSha256;
        }

        public void setManifestSha256(String manifestSha256)
        {
            this.manifestSha256 = manifestSha256;
        }
    }

    private Long id;
    private String businessObjectId;
    private String propertyId;
    private String documentId;
    private Integer versionNo;
    private Integer itemCount;
    private String valueSha256;
    private List<String> sectionIds;
    private boolean includeDescendants;
    private ResultIdentity result;
    /** 服务端装配 value JSON（对象，schemaVersion=cmp-property-value-1） */
    private Object value;
    private String createdAt;

    /** 是否为 v1（演示时代）只读历史记录 —— 不参与正式 54 项进度。 */
    private Boolean legacy;

    /** 该版本定位信息是否完整、能否回查来源（v1 可能为 false）。 */
    private Boolean sourceAvailable;

    public Boolean getLegacy()
    {
        return legacy;
    }

    public void setLegacy(Boolean legacy)
    {
        this.legacy = legacy;
    }

    public Boolean getSourceAvailable()
    {
        return sourceAvailable;
    }

    public void setSourceAvailable(Boolean sourceAvailable)
    {
        this.sourceAvailable = sourceAvailable;
    }

    public Long getId()
    {
        return id;
    }

    public void setId(Long id)
    {
        this.id = id;
    }

    public String getBusinessObjectId()
    {
        return businessObjectId;
    }

    public void setBusinessObjectId(String businessObjectId)
    {
        this.businessObjectId = businessObjectId;
    }

    public String getPropertyId()
    {
        return propertyId;
    }

    public void setPropertyId(String propertyId)
    {
        this.propertyId = propertyId;
    }

    public String getDocumentId()
    {
        return documentId;
    }

    public void setDocumentId(String documentId)
    {
        this.documentId = documentId;
    }

    public Integer getVersionNo()
    {
        return versionNo;
    }

    public void setVersionNo(Integer versionNo)
    {
        this.versionNo = versionNo;
    }

    public Integer getItemCount()
    {
        return itemCount;
    }

    public void setItemCount(Integer itemCount)
    {
        this.itemCount = itemCount;
    }

    public String getValueSha256()
    {
        return valueSha256;
    }

    public void setValueSha256(String valueSha256)
    {
        this.valueSha256 = valueSha256;
    }

    public List<String> getSectionIds()
    {
        return sectionIds;
    }

    public void setSectionIds(List<String> sectionIds)
    {
        this.sectionIds = sectionIds;
    }

    public boolean isIncludeDescendants()
    {
        return includeDescendants;
    }

    public void setIncludeDescendants(boolean includeDescendants)
    {
        this.includeDescendants = includeDescendants;
    }

    public ResultIdentity getResult()
    {
        return result;
    }

    public void setResult(ResultIdentity result)
    {
        this.result = result;
    }

    public Object getValue()
    {
        return value;
    }

    public void setValue(Object value)
    {
        this.value = value;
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
