package com.ruoyi.cmp.dto;

import java.util.List;
import java.util.Map;

/**
 * TASK-CMP-AI-FILL-05：AI 填充预览响应（T1 契约 §4.3）。
 *
 * entries 为当前目录版本的**全部**正式条目（每项恰有一个互斥四态），
 * 汇总计数与条目一一对应；rejections 为 CMP 查证/预检拒绝明细（审计）。
 *
 * @author ruoyi
 */
public class AiFillPreviewResponse
{
    /** 本次请求标识（与服务端发给 AI 的 requestId 一致） */
    private String requestId;

    private String catalogVersion;

    /** 服务端核验的结果身份 */
    private ResultIdentity resultIdentity;

    /** 全部正式条目（54 项，每项恰一态） */
    private List<AiFillEntry> entries;

    /** 汇总：四态计数 + aiDecisions/omittedNoDecision/illegalDecisions */
    private Map<String, Integer> summary;

    /** 预检/查证拒绝与审计明细 */
    private List<Map<String, Object>> rejections;

    /** 发送给 AI 的两棵树快照（仅标题/编号/结构/稳定 ID，供前端与证据核对；无正文） */
    private Object sourceTree;
    private Object formalTree;

    public String getRequestId()
    {
        return requestId;
    }

    public void setRequestId(String requestId)
    {
        this.requestId = requestId;
    }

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

    public List<AiFillEntry> getEntries()
    {
        return entries;
    }

    public void setEntries(List<AiFillEntry> entries)
    {
        this.entries = entries;
    }

    public Map<String, Integer> getSummary()
    {
        return summary;
    }

    public void setSummary(Map<String, Integer> summary)
    {
        this.summary = summary;
    }

    public List<Map<String, Object>> getRejections()
    {
        return rejections;
    }

    public void setRejections(List<Map<String, Object>> rejections)
    {
        this.rejections = rejections;
    }

    public Object getSourceTree()
    {
        return sourceTree;
    }

    public void setSourceTree(Object sourceTree)
    {
        this.sourceTree = sourceTree;
    }

    public Object getFormalTree()
    {
        return formalTree;
    }

    public void setFormalTree(Object formalTree)
    {
        this.formalTree = formalTree;
    }
}
