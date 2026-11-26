package com.ruoyi.cmp.dto;

import java.util.List;
import java.util.Map;

/**
 * TASK-CMP-AI-FILL-05：AI 填充预览请求（T1 契约 §4.1）。
 *
 * 浏览器只上传文档身份、目录版本与人工草稿引用，不上传两棵树或业务原文——
 * 两棵树由服务端从权威数据（已核验结构 + 正式目录）构建。
 *
 * @author ruoyi
 */
public class AiFillPreviewRequest
{
    /** 目录版本（必须与服务端 catalog 版本全等） */
    private String catalogVersion;
    private boolean sourceCoverage;

    public boolean isSourceCoverage() { return sourceCoverage; }
    public void setSourceCoverage(boolean sourceCoverage) { this.sourceCoverage = sourceCoverage; }

    /** 结果身份（前端保存当前浏览结构时携带的版本标识，服务端据此判定版本漂移） */
    private ResultIdentity resultIdentity;

    /** 人工草稿（当前详情页会话内已编辑的章节选择）：propertyId → 选定 sectionIds。
     *  保护优先：这些条目不被 AI 决定覆盖；其章节按直属块展开进占用集合。 */
    private Map<String, List<String>> manualDrafts;

    public String getCatalogVersion()
    {
        return catalogVersion;
    }

    public void setCatalogVersion(String catalogVersion)
    {
        this.catalogVersion = catalogVersion;
    }

    public ResultIdentity getResultIdentity()
    {
        return resultIdentity;
    }

    public void setResultIdentity(ResultIdentity resultIdentity)
    {
        this.resultIdentity = resultIdentity;
    }

    public Map<String, List<String>> getManualDrafts()
    {
        return manualDrafts;
    }

    public void setManualDrafts(Map<String, List<String>> manualDrafts)
    {
        this.manualDrafts = manualDrafts;
    }
}
