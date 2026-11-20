package com.ruoyi.cmp.ai;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * TASK-CMP-AI-FILL-05：AI 平台结构化匹配客户端（服务间调用）。
 *
 * 输入为 T1 契约 v1 的标题专用请求（仅两棵树的标题、显示编号、父子结构、
 * 内部稳定 ID 与协议字段——无正文、无表格、无资产地址、无用户身份、无凭据）；
 * 输出为固定 JSON 契约的 decisions 列表。
 *
 * 实现须有界：连接/读取超时与响应体大小上限由配置注入（cmp.ai.*）。
 *
 * @author ruoyi
 */
public interface CmpAiClient
{
    /**
     * 调用 AI 平台标题匹配端点。
     *
     * @param wireRequest 已按契约构建的请求体（schemaVersion/requestId/sourceTree/formalTree）
     * @return AI 响应（schemaVersion/requestId/decisions），未做业务校验（校验在归并层）
     * @throws CmpAiException 传输失败、超时、非 JSON、响应超限（整次失败语义）
     */
    ObjectNode call(ObjectNode wireRequest) throws CmpAiException;
}
