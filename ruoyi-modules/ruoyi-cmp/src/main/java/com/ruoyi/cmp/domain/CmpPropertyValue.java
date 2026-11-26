package com.ruoyi.cmp.domain;

import java.util.Date;

/**
 * CMP 属性值（cmp_property_value）
 *
 * 追加式版本：同 (business_object_id, property_id) 递增 version_no，旧行保留不更新。
 *
 * @author ruoyi
 */
public class CmpPropertyValue
{
    /** 主键 */
    private Long id;

    /** 外部业务对象 ID（前端传入） */
    private String businessObjectId;

    /** 属性定义 ID（现有清单口径） */
    private String propertyId;

    /** 源文档 */
    private String documentId;

    /** 核验通过的正式结果 jobId */
    private String resultRefJobId;

    /** 核验通过的正式结果 attemptNo */
    private Integer resultRefAttemptNo;

    /** 保存时核验的 manifest 字节哈希 */
    private String manifestSha256;

    /** 已解析章节集合（含后代展开后的实际 sectionId，排序）JSON */
    private String sectionIdsJson;

    /** 请求原值（是否含后代） */
    private Boolean includeDescendants;

    /** 服务端装配的 {items:[...]} JSON */
    private String valueJson;

    /** value_json 规范化 SHA-256（重开一致性核验） */
    private String valueSha256;

    /** 同 (business_object_id, property_id) 递增版本号 */
    private Integer versionNo;

    /**
     * 清除标记（FW04，契约 §5.5）：以**列**为准，不看 JSON 里有无 cleared 键。
     * 清除行是最新有效值本身（items 为空、不占任何块）；旧行恒为 false。
     */
    private Integer cleared;

    /** 创建时间 */
    private Date createdAt;

    public Integer getCleared()
    {
        return cleared;
    }

    public void setCleared(Integer cleared)
    {
        this.cleared = cleared;
    }

    /** 便捷判定：是否清除行（列为 1）。 */
    public boolean isClearedRow()
    {
        return cleared != null && cleared.intValue() == 1;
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

    public String getManifestSha256()
    {
        return manifestSha256;
    }

    public void setManifestSha256(String manifestSha256)
    {
        this.manifestSha256 = manifestSha256;
    }

    public String getSectionIdsJson()
    {
        return sectionIdsJson;
    }

    public void setSectionIdsJson(String sectionIdsJson)
    {
        this.sectionIdsJson = sectionIdsJson;
    }

    public Boolean getIncludeDescendants()
    {
        return includeDescendants;
    }

    public void setIncludeDescendants(Boolean includeDescendants)
    {
        this.includeDescendants = includeDescendants;
    }

    public String getValueJson()
    {
        return valueJson;
    }

    public void setValueJson(String valueJson)
    {
        this.valueJson = valueJson;
    }

    public String getValueSha256()
    {
        return valueSha256;
    }

    public void setValueSha256(String valueSha256)
    {
        this.valueSha256 = valueSha256;
    }

    public Integer getVersionNo()
    {
        return versionNo;
    }

    public void setVersionNo(Integer versionNo)
    {
        this.versionNo = versionNo;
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
