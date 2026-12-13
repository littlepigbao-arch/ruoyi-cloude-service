package com.ruoyi.ai.domain.dto;

import java.util.List;
import java.util.Map;

/**
 * AI 表格助手前端请求体
 *
 * @author ruoyi
 */
public class ChatRequest
{
    /** 用户当前输入的自然语言指令（中文） */
    private String message;

    /** 会话 ID，首轮可由后端生成并回传 */
    private String conversationId;

    /** 兼容旧客户端；模型历史只从服务端数据库读取，此字段不参与提示词 */
    private List<HistoryItem> history;

    /** 当前工作簿的多 Sheet 摘要 */
    private WorkbookContext context;

    /** 客户端元信息 */
    private Map<String, Object> clientMeta;

    /**
     * 阶段 2A：客户端发送时页面所基于的服务器草稿版本（可选）。
     * 服务端查询使用服务器当前草稿；若两者不同，回复必须说明"基于服务器版本"。
     */
    private String loadedRevision;

    /** 阶段 2A：客户端当前分支（可选）。与服务器当前分支不一致时拒绝查询，避免跨分支误导。 */
    private Long branchId;

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }

    public List<HistoryItem> getHistory() { return history; }
    public void setHistory(List<HistoryItem> history) { this.history = history; }

    public WorkbookContext getContext() { return context; }
    public void setContext(WorkbookContext context) { this.context = context; }

    public Map<String, Object> getClientMeta() { return clientMeta; }
    public void setClientMeta(Map<String, Object> clientMeta) { this.clientMeta = clientMeta; }

    public String getLoadedRevision() { return loadedRevision; }
    public void setLoadedRevision(String loadedRevision) { this.loadedRevision = loadedRevision; }

    public Long getBranchId() { return branchId; }
    public void setBranchId(Long branchId) { this.branchId = branchId; }
}
