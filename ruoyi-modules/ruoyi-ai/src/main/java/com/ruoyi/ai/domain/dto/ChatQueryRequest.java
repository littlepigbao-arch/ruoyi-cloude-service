package com.ruoyi.ai.domain.dto;

import com.fasterxml.jackson.databind.JsonNode;

/** 普通聊天只读分页查询请求：spec 字段与 WorkbookQueryService 白名单一致（含 cursor）。 */
public class ChatQueryRequest {
    private Long workbookId;
    private JsonNode spec;

    public Long getWorkbookId() { return workbookId; }
    public void setWorkbookId(Long workbookId) { this.workbookId = workbookId; }
    public JsonNode getSpec() { return spec; }
    public void setSpec(JsonNode spec) { this.spec = spec; }
}
