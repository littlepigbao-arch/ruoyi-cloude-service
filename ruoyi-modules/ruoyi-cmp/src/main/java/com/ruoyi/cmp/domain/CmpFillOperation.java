package com.ruoyi.cmp.domain;

import java.util.Date;

/**
 * 填充批量操作登记（TASK-CMP-FILL-WORKSPACE-07 FW04，契约 §5.3）。
 *
 * <p>{@code operationId} 是客户端生成的操作标识，作为<b>幂等键</b>：
 * 同一 operationId 重复提交必须返回同一份逐项结果，不产生重复版本。
 * 逐项结果整体存于 {@code result_json}，由
 * {@code GET /documents/{id}/fill-operations/{operationId}} 回查（AC19）。</p>
 *
 * @author ruoyi
 */
public class CmpFillOperation
{
    /** 进行中（另一请求尚未提交）。 */
    public static final String STATE_RUNNING = "RUNNING";
    /** 已完成（result_json 可回查）。 */
    public static final String STATE_DONE = "DONE";

    /** 客户端操作编号（主键，1–64 位 [A-Za-z0-9_-]） */
    private String operationId;

    /** 文档 */
    private String documentId;

    /** 请求体规范化 SHA-256（同 ID 不同请求 → 拒绝，防伪造重放） */
    private String requestSha256;

    /**
     * **本次登记**的唯一标识（复核 BLOCKED 第六轮）。
     *
     * <p>请求摘要只标识"请求内容"，两次登记即便内容相同也无法区分；
     * 结算、超时删除、异常清理都必须带上本标识：旧请求不得改写或删除他人重新登记的记录。</p>
     */
    private String claimToken;

    /** RUNNING / DONE */
    private String state;

    /** 逐项回执 JSON（DONE 后有效） */
    private String resultJson;

    private Date createdAt;

    private Date updatedAt;

    public String getOperationId()
    {
        return operationId;
    }

    public void setOperationId(String operationId)
    {
        this.operationId = operationId;
    }

    public String getDocumentId()
    {
        return documentId;
    }

    public void setDocumentId(String documentId)
    {
        this.documentId = documentId;
    }

    public String getRequestSha256()
    {
        return requestSha256;
    }

    public void setRequestSha256(String requestSha256)
    {
        this.requestSha256 = requestSha256;
    }

    public String getClaimToken()
    {
        return claimToken;
    }

    public void setClaimToken(String claimToken)
    {
        this.claimToken = claimToken;
    }

    public String getState()
    {
        return state;
    }

    public void setState(String state)
    {
        this.state = state;
    }

    public String getResultJson()
    {
        return resultJson;
    }

    public void setResultJson(String resultJson)
    {
        this.resultJson = resultJson;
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

    public boolean isDone()
    {
        return STATE_DONE.equals(state);
    }
}
