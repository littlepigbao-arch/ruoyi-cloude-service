package com.ruoyi.ai.domain.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * AI 表格助手响应数据体
 *
 * @author ruoyi
 */
public class ChatResponse
{
    /** 给用户看的自然语言回复（显示在对话气泡里） */
    private String reply;

    /** 回传会话 ID */
    private String conversationId;

    /** 结构化指令数组，前端逐条执行；可为空数组（纯回复） */
    private List<Action> actions;

    /** 预留，默认 false */
    private Boolean needFeedback = false;

    /**
     * 阶段 2A：普通聊天只读查询的结构化结果（hits/totals/complete/source 等）。
     * 可选字段，缺省时 JSON 中不出现，保持旧响应兼容。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private JsonNode queryResult;

    public String getReply() { return reply; }
    public void setReply(String reply) { this.reply = reply; }

    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }

    public List<Action> getActions() { return actions; }
    public void setActions(List<Action> actions) { this.actions = actions; }

    public Boolean getNeedFeedback() { return needFeedback; }
    public void setNeedFeedback(Boolean needFeedback) { this.needFeedback = needFeedback; }

    public JsonNode getQueryResult() { return queryResult; }
    public void setQueryResult(JsonNode queryResult) { this.queryResult = queryResult; }
}
