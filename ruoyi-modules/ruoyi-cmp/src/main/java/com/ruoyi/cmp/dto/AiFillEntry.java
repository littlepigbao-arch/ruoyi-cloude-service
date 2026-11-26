package com.ruoyi.cmp.dto;

/**
 * TASK-CMP-AI-FILL-05：AI 填充预览的正式条目级结果（四态互斥，合计恒等 54）。
 *
 * @author ruoyi
 */
public class AiFillEntry
{
    private String propertyId;
    private String groupId;
    private String title;
    /** SAVED / MANUAL_DRAFT / AI_FILLED / MANUAL_REQUIRED */
    private String state;
    /** AI 草稿或人工草稿引用的源章节（AI_FILLED 与 MANUAL_DRAFT 有值） */
    private java.util.List<String> sectionIds;
    /** 来源章节显示编号（按源树顺序） */
    private java.util.List<String> sectionNumbers;
    /** 来源章节物理页（headingPage，人工回查用） */
    private java.util.List<Integer> sectionPages;
    /**
     * 来源章节是否包含后代。V1.1 同名归类裁剪后为 false：
     * 草稿 sectionIds 已是“精确章节列表”，保存时不得再按后代展开（否则会带回被剔除的章节）。
     */
    private Boolean includeDescendants;
    /** 原因码：AI 层三码或 CMP 查证层（EMPTY_SECTION/CONTENT_CONFLICT/NO_AI_DECISION） */
    private String reasonCode;
    /** 原因分层：AI_INFERENCE / CMP_VERIFIED */
    private String reasonLayer;
    /** CMP 查证细节（MULTI_CLAIM/PROTECTED_OCCUPIED 及涉及的块/章节） */
    private String reasonDetail;

    public String getPropertyId()
    {
        return propertyId;
    }

    public void setPropertyId(String propertyId)
    {
        this.propertyId = propertyId;
    }

    public String getGroupId()
    {
        return groupId;
    }

    public void setGroupId(String groupId)
    {
        this.groupId = groupId;
    }

    public String getTitle()
    {
        return title;
    }

    public void setTitle(String title)
    {
        this.title = title;
    }

    public String getState()
    {
        return state;
    }

    public void setState(String state)
    {
        this.state = state;
    }

    public java.util.List<String> getSectionIds()
    {
        return sectionIds;
    }

    public void setSectionIds(java.util.List<String> sectionIds)
    {
        this.sectionIds = sectionIds;
    }

    public java.util.List<String> getSectionNumbers()
    {
        return sectionNumbers;
    }

    public void setSectionNumbers(java.util.List<String> sectionNumbers)
    {
        this.sectionNumbers = sectionNumbers;
    }

    public java.util.List<Integer> getSectionPages()
    {
        return sectionPages;
    }

    public void setSectionPages(java.util.List<Integer> sectionPages)
    {
        this.sectionPages = sectionPages;
    }

    public String getReasonCode()
    {
        return reasonCode;
    }

    public void setReasonCode(String reasonCode)
    {
        this.reasonCode = reasonCode;
    }

    public String getReasonLayer()
    {
        return reasonLayer;
    }

    public void setReasonLayer(String reasonLayer)
    {
        this.reasonLayer = reasonLayer;
    }

    public String getReasonDetail()
    {
        return reasonDetail;
    }

    public void setReasonDetail(String reasonDetail)
    {
        this.reasonDetail = reasonDetail;
    }

    public Boolean getIncludeDescendants()
    {
        return includeDescendants;
    }

    public void setIncludeDescendants(Boolean includeDescendants)
    {
        this.includeDescendants = includeDescendants;
    }
}
