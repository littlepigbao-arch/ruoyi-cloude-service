package com.ruoyi.cmp.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A4 创建解析任务请求体
 *
 * 仅接受幂等键；parseOptions 服务端固定，不接受前端任意值。
 *
 * @author ruoyi
 */
@JsonIgnoreProperties(ignoreUnknown = false)
public class ParseJobCreateRequest
{
    /** 幂等键：8-128 位 [A-Za-z0-9._-]，前端会话内生成一次、双击复用 */
    private String idempotencyKey;

    public String getIdempotencyKey()
    {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey)
    {
        this.idempotencyKey = idempotencyKey;
    }
}
