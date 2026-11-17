package com.ruoyi.cmp.dto;

import java.util.List;

/**
 * B1/B2 属性值请求体（§6）
 *
 * @author ruoyi
 */
public class PropertyValueRequest
{
    /** 属性定义 ID（必填） */
    private String propertyId;

    /** 外部业务对象 ID（必填） */
    private String businessObjectId;

    /** 可选：指定结果（Python jobId pj-...）；缺省用文档最新核验结果 */
    private String resultId;

    /** 选中章节集合 */
    private List<String> sectionIds;

    /** 是否展开后代章节 */
    private boolean includeDescendants;

    public String getPropertyId()
    {
        return propertyId;
    }

    public void setPropertyId(String propertyId)
    {
        this.propertyId = propertyId;
    }

    public String getBusinessObjectId()
    {
        return businessObjectId;
    }

    public void setBusinessObjectId(String businessObjectId)
    {
        this.businessObjectId = businessObjectId;
    }

    public String getResultId()
    {
        return resultId;
    }

    public void setResultId(String resultId)
    {
        this.resultId = resultId;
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
}
