package com.ruoyi.ai.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.AgentJson;
import com.ruoyi.ai.agent.data.WorkbookQueryService;
import com.ruoyi.ai.domain.AiConversation;
import com.ruoyi.ai.domain.AiMessage;
import com.ruoyi.ai.domain.dto.ChatRequest;
import com.ruoyi.ai.domain.dto.ChatResponse;
import com.ruoyi.ai.domain.dto.Action;
import com.ruoyi.ai.mapper.AiConversationMapper;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.AiMessageMapper;
import com.ruoyi.ai.service.AiChatService;
import com.ruoyi.ai.service.LlmClient;
import com.ruoyi.ai.service.LlmResponse;
import com.ruoyi.ai.service.LlmUnavailableException;
import com.ruoyi.ai.service.PromptBuilder;
import com.ruoyi.common.core.domain.R;
import com.ruoyi.common.security.utils.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ruoyi.ai.agent.AgentJson.obj;

/**
 * AI 表格助手聊天服务实现
 *
 * @author ruoyi
 */
@Service
public class AiChatServiceImpl implements AiChatService
{
    private static final Logger log = LoggerFactory.getLogger(AiChatServiceImpl.class);

    private static final int HISTORY_LIMIT = 10;

    /** 503 状态码：前端规范约定的"服务不可用，回退本地 mock" */
    private static final int SERVICE_UNAVAILABLE = 503;

    @Autowired
    private AiConversationMapper conversationMapper;

    @Autowired
    private AiWorkbookMapper workbookMapper;

    @Autowired
    private AiMessageMapper messageMapper;

    @Autowired
    private LlmClient llmClient;

    @Autowired
    private PromptBuilder promptBuilder;

    @Autowired
    private com.ruoyi.ai.agent.ControlledWriteService controlledWrites;

    /** 阶段 2A：只读查询来源（服务端可信快照）。可选注入，缺失时查询请求会如实回退。 */
    @Autowired(required = false)
    private com.ruoyi.ai.agent.AgentRunService agentRuns;

    /** 普通聊天查询预算，沿用内核默认值，可用配置覆盖。 */
    @org.springframework.beans.factory.annotation.Value("${ai.chat.query-max-cells:2000000}")
    private long queryMaxCells;

    @org.springframework.beans.factory.annotation.Value("${ai.chat.query-timeout-ms:3000}")
    private long queryTimeoutMs;

    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    @Transactional(rollbackFor = Exception.class)
    public R<ChatResponse> chat(ChatRequest req)
    {
        Long userId;
        String username;
        try
        {
            userId = SecurityUtils.getUserId();
            username = SecurityUtils.getUsername();
        }
        catch (Throwable e)
        {
            // 直接访问服务（未经网关 AuthFilter）时，SecurityContextHolder 无登录用户
            log.warn("[AiChat] 未获取到登录用户: {}", e.getMessage());
            return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期");
        }
        if (userId == null)
        {
            return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期");
        }

        // 1. 会话 ID 处理（前端传则用之，否则生成新的）
        String conversationId = req.getConversationId();
        if (conversationId == null || conversationId.trim().isEmpty())
        {
            conversationId = UUID.randomUUID().toString().replace("-", "");
        }

        // 2. 校验会话归属及工作簿绑定，再读取/写入任何消息
        AiConversation conv = conversationMapper.selectByConvId(conversationId);
        Long workbookId = req.getContext() == null ? null : req.getContext().getWorkbookId();
        if (workbookId != null && workbookMapper.countByIdAndUserId(workbookId, userId) == 0)
        {
            return R.fail("工作簿不存在或无权访问");
        }
        if (conv == null)
        {
            conv = new AiConversation();
            conv.setConversationId(conversationId);
            conv.setUserId(userId);
            conv.setWorkbookId(workbookId);
            if (req.getContext() != null)
            {
                conv.setWorkbookName(req.getContext().getWorkbookName());
                conv.setSheetName(req.getContext().getActiveSheetName());
            }
            conv.setStatus("0");
            conv.setCreateBy(username);
            conv.setCreateTime(new Date());
            conversationMapper.insertConversation(conv);
        }
        else if (!userId.equals(conv.getUserId()) ||
                (conv.getWorkbookId() == null ? workbookId != null : !conv.getWorkbookId().equals(workbookId)))
        {
            return R.fail("会话不存在或无权访问");
        }

        // 当前消息尚未入库，避免在模型输入中出现两次。
        List<AiMessage> dbHistory = messageMapper.selectRecentByConvId(conversationId, HISTORY_LIMIT);

        // 3. 持久化用户消息
        AiMessage userMsg = new AiMessage();
        userMsg.setConversationId(conversationId);
        userMsg.setRole("user");
        userMsg.setContent(req.getMessage() == null ? "" : req.getMessage());
        userMsg.setCreateBy(username);
        userMsg.setCreateTime(new Date());
        messageMapper.insertMessage(userMsg);

        // 4. 由服务端可信历史组装 messages
        List<Map<String, String>> messages;
        try
        {
            messages = promptBuilder.withQueryContract(promptBuilder.buildMessages(req, dbHistory, controlledWrites.formatActionsEnabled(), controlledWrites.filterActionsEnabled(), controlledWrites.formulaActionsEnabled(), controlledWrites.mergeActionsEnabled(), controlledWrites.structureActionsEnabled(), controlledWrites.sheetActionsEnabled(), controlledWrites.sheetRenameActionsEnabled(), controlledWrites.sheetCopyActionsEnabled(), controlledWrites.sheetDeleteActionsEnabled()));
        }
        catch (Exception e)
        {
            log.error("[AiChat] 构造 prompt 失败", e);
            return R.fail(SERVICE_UNAVAILABLE, "AI 服务暂时不可用");
        }

        // 5. 调用大模型
        LlmResponse llmResp;
        try
        {
            llmResp = llmClient.chat(messages);
        }
        catch (LlmUnavailableException e)
        {
            log.warn("[AiChat] 大模型不可用: {}", e.getMessage());
            return R.fail(SERVICE_UNAVAILABLE, "AI 服务暂时不可用");
        }
        catch (Exception e)
        {
            log.error("[AiChat] 大模型调用异常", e);
            return R.fail(SERVICE_UNAVAILABLE, "AI 服务暂时不可用");
        }

        String firstContent = llmResp.getContent() == null ? "" : llmResp.getContent().trim();

        // 6. 有界两段式：第一段只输出 {"query":{...}} 时，服务端执行一次真实查询，再二次调用模型生成回答。
        ChatResponse chatResp;
        String executionMode = null;
        JsonNode querySpec = queryNode(parseJsonTree(firstContent));
        if (querySpec != null)
        {
            chatResp = answerWithQuery(req, userId, messages, firstContent, querySpec);
        }
        else
        {
            try
            {
                chatResp = parseChatResponse(firstContent);
                if (chatResp.getReply() == null || chatResp.getReply().trim().isEmpty())
                {
                    chatResp.setReply(firstContent.length() > 200 ? firstContent.substring(0, 200) + "..." : firstContent);
                }
            }
            catch (Exception e)
            {
                log.error("[AiChat] 解析模型输出失败: {}", e.getMessage());
                return R.fail(SERVICE_UNAVAILABLE, "AI 服务暂时不可用");
            }
            try {
                executionMode = com.ruoyi.ai.agent.WriteManifest.checkChatTransport(
                    mapper.valueToTree(chatResp.getActions()==null?java.util.Collections.emptyList():chatResp.getActions()),
                    mapper.valueToTree(req.getClientMeta()), controlledWrites.enabled(), controlledWrites.formatActionsEnabled(), controlledWrites.filterActionsEnabled(), controlledWrites.formulaActionsEnabled(), controlledWrites.mergeActionsEnabled(), controlledWrites.structureActionsEnabled(), controlledWrites.sheetActionsEnabled(), controlledWrites.sheetRenameActionsEnabled(), controlledWrites.sheetCopyActionsEnabled(), controlledWrites.sheetDeleteActionsEnabled());
            } catch (IllegalArgumentException unsupported) { return R.fail(409, unsupported.getMessage()); }
            try { normalizeActionTargets(chatResp, req); }
            catch (IllegalArgumentException invalidTarget) { return R.fail(422, invalidTarget.getMessage()); }
        }

        chatResp.setConversationId(conversationId);

        // 7. 持久化助手消息（含 actions JSON 字符串）
        AiMessage assistantMsg = new AiMessage();
        assistantMsg.setConversationId(conversationId);
        assistantMsg.setRole("assistant");
        assistantMsg.setContent(("controlled-values".equals(executionMode) ? "[动作生成记录，未代表已执行或保存；实际结果以受控任务账本为准]\n" : "") + chatResp.getReply());
        try
        {
            assistantMsg.setActions(mapper.writeValueAsString(chatResp.getActions()));
        }
        catch (Exception ignore)
        {
        }
        assistantMsg.setPromptTokens(llmResp.getPromptTokens());
        assistantMsg.setCompletionTokens(llmResp.getCompletionTokens());
        assistantMsg.setTotalTokens(llmResp.getTotalTokens());
        assistantMsg.setModel(llmResp.getModel());
        assistantMsg.setCreateBy(username);
        assistantMsg.setCreateTime(new Date());
        messageMapper.insertMessage(assistantMsg);

        // 8. 更新会话最后更新时间
        conversationMapper.updateTime(conversationId, username);

        return R.ok(chatResp);
    }

    /**
     * P1-3：普通聊天只读分页查询。鉴权/属主统一 P1-1 错误；不调用模型、不写工作簿/草稿；
     * spec 非法与 cursor 失效均 409，cursor 原因原样透出内核消息。
     */
    @Override
    public R<ObjectNode> query(Long workbookId, JsonNode spec)
    {
        Long userId;
        try { userId = SecurityUtils.getUserId(); }
        catch (Throwable e) { return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期"); }
        if (userId == null) return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期");
        if (workbookId == null) return R.fail(409, com.ruoyi.ai.agent.AgentRunService.WORKBOOK_UNAVAILABLE);
        ObjectNode source;
        try { source = agentRuns == null ? null : agentRuns.readOnlySnapshot(workbookId, userId); }
        catch (IllegalArgumentException unavailable) { return R.fail(409, unavailable.getMessage()); }
        if (source == null) return R.fail(SERVICE_UNAVAILABLE, "服务端只读查询未启用");
        try
        {
            return R.ok(executeQueryPage(source.path("snapshot"), source.path("revision").asText(), spec, queryMaxCells, queryTimeoutMs));
        }
        catch (IllegalArgumentException invalid)
        {
            String message = invalid.getMessage() == null ? "QUERY_SPEC_INVALID: 查询条件无效" : invalid.getMessage();
            return R.fail(409, message);
        }
    }

    /** 分页逻辑的离线可测入口：与 /ai/chat/query 使用同一内核与有界结果裁剪。 */
    static ObjectNode executeQueryPage(JsonNode snapshot, String sourceRevision, JsonNode spec, long maxCells, long timeoutMs)
    {
        return boundedQueryResult(WorkbookQueryService.execute(snapshot, sourceRevision, spec,
            new WorkbookQueryService.Budget(maxCells, timeoutMs)));
    }

    /**
     * 兼容旧 Prompt/模型输出：未提供 V2 target 时只允许落到当前活动 Sheet，
     * 并在返回前补齐稳定 sheetId，避免前端仅按名称或 range 前缀猜测目标。
     */
    private void normalizeActionTargets(ChatResponse response, ChatRequest request)
    {
        if (response.getActions() == null) return;
        for (Action action : response.getActions())
        {
            com.ruoyi.ai.service.ActionTargetValidator.normalize(action, request.getContext());
        }
    }

    /**
     * 阶段 2A（决策一）：普通聊天有界两段式。最多执行一次真实查询；查询未完成时必须显式说明；
     * 第二段模型失败时如实返回已查到的结果，不吞掉查询结果。
     */
    private ChatResponse answerWithQuery(ChatRequest req, Long userId, List<Map<String, String>> firstMessages,
                                         String firstContent, JsonNode querySpec)
    {
        ChatResponse out = new ChatResponse();
        out.setNeedFeedback(false);
        out.setActions(new ArrayList<>());
        Long workbookId = req.getContext() == null ? null : req.getContext().getWorkbookId();
        String failure = null;
        ObjectNode source = null;
        if (workbookId == null) failure = "缺少工作簿上下文，无法确定查询来源";
        else if (agentRuns == null) failure = "服务端只读查询未启用";
        if (failure == null)
        {
            try { source = agentRuns.readOnlySnapshot(workbookId, userId); }
            catch (RuntimeException unreadable)
            {
                log.warn("[AiChat] 读取查询来源失败: {}", unreadable.getMessage());
                failure = unreadable.getMessage() == null ? "读取服务端快照失败" : unreadable.getMessage();
            }
        }
        if (failure != null)
        {
            ObjectNode rejected = obj().put("status", "REJECTED").put("complete", false).put("reason", failure);
            out.setQueryResult(rejected);
            out.setReply("查询未执行：" + failure + "。请补充工作簿上下文，或直接描述需要的列与条件。");
            return out;
        }
        ObjectNode kernel;
        Long clientBranch = req.getBranchId();
        if (clientBranch != null && clientBranch.longValue() != source.path("branchId").asLong())
        {
            String reason = "客户端分支与服务器当前分支不一致，查询未执行";
            ObjectNode rejected = obj().put("status", "REJECTED").put("complete", false).put("reason", reason);
            out.setQueryResult(rejected);
            out.setReply("查询未执行：" + reason + "。请重新打开当前分支后再试。");
            return out;
        }
        try
        {
            kernel = WorkbookQueryService.execute(source.path("snapshot"), source.path("revision").asText(), querySpec,
                new WorkbookQueryService.Budget(queryMaxCells, queryTimeoutMs));
        }
        catch (IllegalArgumentException invalid)
        {
            String reason = invalid.getMessage() == null ? "查询条件无效" : invalid.getMessage();
            ObjectNode rejected = obj().put("status", "REJECTED").put("complete", false).put("reason", reason);
            out.setQueryResult(rejected);
            out.setReply("查询未执行：服务端未接受该查询条件（" + reason + "）。请按契约重新描述条件后再试。");
            return out;
        }
        ObjectNode bounded = boundedQueryResult(kernel);
        out.setQueryResult(bounded);
        String clientLoaded = req.getLoadedRevision();
        boolean clientDeclared = clientLoaded != null && !clientLoaded.trim().isEmpty();
        boolean versionMismatch = clientDeclared && !clientLoaded.trim().equals(source.path("loadedRevision").asText());
        if (clientDeclared && bounded.get("source") instanceof ObjectNode)
        {
            ObjectNode sourceInfo = (ObjectNode) bounded.get("source");
            sourceInfo.put("clientLoadedRevision", clientLoaded.trim());
            sourceInfo.put("versionMatch", !versionMismatch);
        }
        String reply;
        try
        {
            LlmResponse second = llmClient.chat(queryAnswerMessages(firstMessages, firstContent, bounded));
            String secondContent = second.getContent() == null ? "" : second.getContent().trim();
            ChatResponse parsed = parseChatResponse(secondContent);
            reply = parsed.getReply() == null ? "" : parsed.getReply().trim();
            // 模型在第二段又要求查询时不执行第二次查询，改用确定性摘要兜底。
            if (reply.isEmpty() || queryNode(parseJsonTree(secondContent)) != null)
            {
                reply = deterministicQueryReply(bounded);
            }
        }
        catch (Exception secondFailure)
        {
            String why = secondFailure.getMessage() == null ? secondFailure.getClass().getSimpleName() : secondFailure.getMessage();
            reply = "已按条件执行查询，命中 " + bounded.path("totals").path("matched").asLong() + " 条"
                + (bounded.path("complete").asBoolean() ? "" : "（查询未完成：" + bounded.path("reason").asText() + "）")
                + "；但回答生成失败：" + why + "。以上查询结果已随响应返回。";
        }
        if (!bounded.path("complete").asBoolean())
        {
            reply = "查询未完成：" + bounded.path("reason").asText() + "。\n" + reply;
        }
        if (versionMismatch)
        {
            reply = reply + "\n\n（注意：查询结果基于服务器版本 " + source.path("revision").asText()
                + "，页面加载的版本 " + clientLoaded.trim() + " 可能已过期。）";
        }
        out.setReply(reply);
        return out;
    }

    /** 第一段输出里的合法 query 对象；不存在或不是对象时返回 null（走原普通回答路径）。 */
    static JsonNode queryNode(JsonNode tree)
    {
        if (tree == null || !tree.isObject()) return null;
        JsonNode query = tree.get("query");
        return query != null && query.isObject() ? query : null;
    }

    /** 宽容解析：去 markdown 围栏后取最外层 JSON 对象；失败返回 null，不影响原兜底路径。 */
    static JsonNode parseJsonTree(String content)
    {
        if (content == null) return null;
        String text = content.trim()
            .replaceAll("(?s)^```[a-zA-Z]*\\s*", "")
            .replaceAll("(?s)\\s*```$", "")
            .trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end < start) return null;
        try { return AgentJson.JSON.readTree(text.substring(start, end + 1)); }
        catch (Exception invalid) { return null; }
    }

    /** 回前端/喂模型的有界结果：不包含 sheets 覆盖明细，hits 只有当前页。 */
    static ObjectNode boundedQueryResult(JsonNode kernel)
    {
        ObjectNode out = obj();
        out.put("status", kernel.path("status").asText());
        out.put("complete", kernel.path("complete").asBoolean(false));
        out.set("reason", kernel.path("reason").deepCopy());
        out.set("query", kernel.path("query").deepCopy());
        out.set("source", kernel.path("source").deepCopy());
        out.set("rules", kernel.path("rules").deepCopy());
        out.set("totals", kernel.path("totals").deepCopy());
        out.set("pages", kernel.path("pages").deepCopy());
        out.set("hits", kernel.path("hits").deepCopy());
        out.set("warnings", kernel.path("warnings").deepCopy());
        return out;
    }

    /** 第二段 messages：保留第一段上下文 + 第一段原始 query 输出 + 查询结果 + 禁止再次查询的规则。 */
    static List<Map<String, String>> queryAnswerMessages(List<Map<String, String>> firstMessages,
                                                         String firstContent, ObjectNode bounded)
    {
        List<Map<String, String>> messages = new ArrayList<>(firstMessages);
        Map<String, String> assistant = new HashMap<>(2);
        assistant.put("role", "assistant");
        assistant.put("content", firstContent);
        messages.add(assistant);
        Map<String, String> rules = new HashMap<>(2);
        rules.put("role", "system");
        rules.put("content", PromptBuilder.QUERY_ANSWER_SYSTEM);
        messages.add(rules);
        Map<String, String> result = new HashMap<>(2);
        result.put("role", "user");
        result.put("content", "服务端已按条件执行查询，结果（JSON）如下：\n" + bounded.toString()
            + "\n\n请基于该结果回答我最初的问题。只允许使用该结果与上文已有信息，不得再次请求查询，不得编造数据。");
        messages.add(result);
        return messages;
    }

    /** 第二段模型不可用/重复请求查询时的确定性回退摘要。 */
    static String deterministicQueryReply(ObjectNode bounded)
    {
        StringBuilder sb = new StringBuilder();
        boolean complete = bounded.path("complete").asBoolean(false);
        sb.append(complete ? "查询完成" : "查询未完成")
            .append("：命中 ").append(bounded.path("totals").path("matched").asLong()).append(" 条");
        if (!complete) sb.append("（原因：").append(bounded.path("reason").asText()).append("）");
        sb.append("。");
        int shown = 0;
        for (JsonNode hit : bounded.path("hits"))
        {
            if (shown >= 10)
            {
                sb.append("\n…（仅显示前 10 条）");
                break;
            }
            shown++;
            sb.append("\n- ").append(hit.path("sheetName").asText()).append("!").append(hit.path("address").asText())
                .append(" = ").append(hit.path("matchedValue").asText());
        }
        if (shown == 0 && complete) sb.append("\n没有命中记录。");
        return sb.toString();
    }

    @Override
    public R<List<AiMessage>> history(String conversationId)
    {
        if (conversationId == null || conversationId.trim().isEmpty())
        {
            return R.fail("会话 ID 不能为空");
        }

        Long userId;
        try
        {
            userId = SecurityUtils.getUserId();
        }
        catch (Throwable e)
        {
            return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期");
        }
        if (userId == null)
        {
            return R.fail(SERVICE_UNAVAILABLE, "未登录或登录已过期");
        }

        // 校验会话归属，防止越权查询他人会话
        AiConversation conv = conversationMapper.selectByConvId(conversationId);
        if (conv == null || !userId.equals(conv.getUserId()))
        {
            return R.fail("会话不存在或无权访问");
        }

        List<AiMessage> messages = messageMapper.selectByConvId(conversationId);
        return R.ok(messages);
    }

    /**
     * 解析模型输出为 ChatResponse，带 JSON 修复兜底：
     * 1. 直接解析；2. 提取最外层 {}、去围栏、补齐未闭合的引号/括号后重试；
     * 3. 仍失败则提取 reply 文本、actions 置空，避免大输出被截断后落到 503。
     */
    private ChatResponse parseChatResponse(String content)
    {
        try
        {
            return mapper.readValue(content, ChatResponse.class);
        }
        catch (Exception first)
        {
            String repaired = repairJson(content);
            if (repaired != null)
            {
                try
                {
                    return mapper.readValue(repaired, ChatResponse.class);
                }
                catch (Exception second)
                {
                    log.warn("[AiChat] JSON 修复后仍解析失败: {}", second.getMessage());
                }
            }
            // 最终兜底：至少返回 reply，不让用户看到 503
            log.warn("[AiChat] 模型输出 JSON 非法，已降级为纯文本回复，原文前 200 字: {}", truncate(content, 200));
            ChatResponse fallback = new ChatResponse();
            fallback.setReply(extractReply(content));
            fallback.setActions(new ArrayList<>());
            fallback.setNeedFeedback(false);
            return fallback;
        }
    }

    /**
     * 修复被截断/包裹的 JSON：去 markdown 围栏 → 取最外层 {} → 补齐未闭合结构
     */
    private String repairJson(String raw)
    {
        if (raw == null) return null;
        String s = raw.trim();
        s = s.replaceAll("(?s)^```[a-zA-Z]*\\s*", "");
        s = s.replaceAll("(?s)\\s*```$", "");
        s = s.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end < start) return null;
        String json = s.substring(start, end + 1);
        return balanceJson(json);
    }

    /**
     * 补齐未闭合的字符串 / 数组 / 对象（截断在字符串中间时先闭合引号）
     */
    private String balanceJson(String json)
    {
        StringBuilder sb = new StringBuilder(json);
        boolean inStr = false;
        boolean esc = false;
        int brace = 0;
        int bracket = 0;
        for (int i = 0; i < sb.length(); i++)
        {
            char c = sb.charAt(i);
            if (inStr)
            {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; continue; }
            if (c == '{') brace++;
            else if (c == '}') brace--;
            else if (c == '[') bracket++;
            else if (c == ']') bracket--;
        }
        if (inStr) sb.append('"');
        while (bracket > 0) { sb.append(']'); bracket--; }
        while (brace > 0) { sb.append('}'); brace--; }
        return sb.toString();
    }

    /**
     * 从非法 JSON 中尽力提取 reply 文本
     */
    private String extractReply(String content)
    {
        if (content == null) return "";
        Matcher m = Pattern.compile("\"reply\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(content);
        if (m.find())
        {
            return m.group(1).replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return content.length() > 200 ? content.substring(0, 200) + "..." : content;
    }

    private String truncate(String s, int max)
    {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
