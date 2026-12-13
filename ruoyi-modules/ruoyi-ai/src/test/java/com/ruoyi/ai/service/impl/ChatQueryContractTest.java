package com.ruoyi.ai.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.data.WorkbookQueryService;
import com.ruoyi.ai.domain.dto.ChatRequest;
import com.ruoyi.ai.service.PromptBuilder;
import junit.framework.TestCase;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 2A 决策一：普通聊天有界两段式的协议/结果契约（纯离线）。
 * 覆盖 prompt 契约、query 识别、有界结果裁剪、第二段 messages 与确定性回退摘要。
 */
public class ChatQueryContractTest extends TestCase {

    private static ObjectNode snapshot(boolean truncated) {
        ObjectNode header = obj();
        header.set("0", obj().put("v", "编号"));
        ObjectNode dataRow = obj();
        dataRow.set("1", obj().put("v", "007"));
        ObjectNode cells = obj();
        cells.set("0", header);
        cells.set("1", dataRow);
        ObjectNode sheet = obj().put("id", "s1").put("name", "Sheet1").put("rowCount", 10).put("columnCount", 3);
        sheet.set("cellData", cells);
        ObjectNode book = obj();
        ObjectNode sheets = obj();
        sheets.set("s1", sheet);
        book.set("sheets", sheets);
        book.set("sheetOrder", arr().add("s1"));
        if (truncated) {
            book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_FIELD, true);
            book.put(WorkbookQueryService.SNAPSHOT_TRUNCATED_REASON_FIELD, "manualSnapshot fallback");
        }
        return book;
    }

    private static ObjectNode spec() {
        return (ObjectNode) parse("{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]},\"pageSize\":20}");
    }

    private static ObjectNode kernel(boolean truncated) {
        return WorkbookQueryService.execute(snapshot(truncated), "rev-1", spec(), new WorkbookQueryService.Budget());
    }

    public void testQueryContractIsAppendedToSystemPrompt() {
        ChatRequest request = new ChatRequest();
        request.setMessage("在 B 列查找 007");
        PromptBuilder builder = new PromptBuilder();
        List<Map<String, String>> messages = builder.withQueryContract(builder.buildMessages(request, new ArrayList<>()));
        String system = messages.get(0).get("content");
        assertTrue(system.contains("只读查询协议"));
        assertTrue(system.contains("\"query\""));
        assertTrue(system.contains("equals"));
        assertTrue(system.contains("contains"));
        assertTrue(system.contains("不做类型转换"));
        assertTrue(system.contains("不得输出 SQL/JS/表达式"));
    }

    public void testQueryNodeOnlyAcceptsObject() {
        assertNotNull(ChatQueryContractTestSupport.queryNode(parse("{\"query\":{\"where\":{}}}")));
        assertNull(ChatQueryContractTestSupport.queryNode(parse("{\"reply\":\"hi\",\"actions\":[]}")));
        assertNull(ChatQueryContractTestSupport.queryNode(parse("{\"query\":\"select * from x\"}")));
        assertNull(ChatQueryContractTestSupport.queryNode(null));
    }

    public void testParseJsonTreeToleratesCodeFence() {
        JsonNode tree = ChatQueryContractTestSupport.parseJsonTree("```json\n{\"query\":{\"where\":{}}}\n```");
        assertNotNull(tree);
        assertTrue(tree.path("query").isObject());
    }

    public void testBoundedQueryResultDropsSheetCoverageAndKeepsHits() {
        ObjectNode bounded = ChatQueryContractTestSupport.bounded( kernel(false));
        assertFalse("回前端的结果不应包含 sheets 明细", bounded.has("sheets"));
        assertEquals("COMPLETE", bounded.path("status").asText());
        assertTrue(bounded.path("complete").asBoolean());
        assertEquals(1, bounded.path("hits").size());
        assertEquals("B2", bounded.path("hits").get(0).path("address").asText());
        assertEquals(1L, bounded.path("totals").path("matched").asLong());
        assertEquals("rev-1", bounded.path("source").path("revision").asText());
        assertFalse(bounded.path("source").path("truncated").asBoolean());
    }

    public void testTruncatedSnapshotIsIncompleteAndBoundedResultKeepsWarning() {
        ObjectNode bounded = ChatQueryContractTestSupport.bounded(kernel(true));
        assertEquals("INCOMPLETE", bounded.path("status").asText());
        assertFalse(bounded.path("complete").asBoolean());
        assertTrue(bounded.path("reason").asText(), bounded.path("reason").asText().contains("SOURCE_TRUNCATED"));
        assertTrue(bounded.path("source").path("truncated").asBoolean());
        assertEquals("已命中的行仍应返回，供用户判断", 1, bounded.path("hits").size());
        assertTrue(bounded.path("warnings").toString().contains("SOURCE_TRUNCATED"));
    }

    public void testDeterministicReplyDistinguishesCompleteAndIncomplete() {
        String complete = ChatQueryContractTestSupport.reply(kernel(false));
        assertTrue(complete.contains("查询完成"));
        assertTrue(complete.contains("B2"));
        String incomplete = ChatQueryContractTestSupport.reply(kernel(true));
        assertTrue(incomplete.contains("查询未完成"));
        assertTrue(incomplete.contains("SOURCE_TRUNCATED"));
    }

    public void testQueryAnswerMessagesAppendResultAndForbidSecondQuery() {
        List<Map<String, String>> first = new ArrayList<>();
        Map<String, String> system = new HashMap<>();
        system.put("role", "system");
        system.put("content", "base");
        first.add(system);
        Map<String, String> user = new HashMap<>();
        user.put("role", "user");
        user.put("content", "原问题");
        first.add(user);
        ObjectNode bounded = ChatQueryContractTestSupport.bounded(kernel(false));

        List<Map<String, String>> second = ChatQueryContractTestSupport.answerMessages(first, "{\"query\":{}}", bounded);
        assertEquals(5, second.size());
        assertEquals("assistant", second.get(2).get("role"));
        assertEquals("{\"query\":{}}", second.get(2).get("content"));
        assertEquals("system", second.get(3).get("role"));
        assertTrue(second.get(3).get("content").contains("不能再请求查询"));
        assertTrue(second.get(3).get("content").contains("查询未完成"));
        assertEquals("user", second.get(4).get("role"));
        assertTrue(second.get(4).get("content").contains("服务端已按条件执行查询"));
        assertTrue(second.get(4).get("content").contains("\"address\":\"B2\""));
    }
}

/** 把包级私有的静态辅助方法集中暴露给测试，避免在测试里复制实现。 */
final class ChatQueryContractTestSupport {
    private ChatQueryContractTestSupport() {
    }

    static JsonNode queryNode(JsonNode tree) {
        return AiChatServiceImpl.queryNode(tree);
    }

    static JsonNode parseJsonTree(String content) {
        return AiChatServiceImpl.parseJsonTree(content);
    }

    static ObjectNode bounded(JsonNode kernel) {
        return AiChatServiceImpl.boundedQueryResult(kernel);
    }

    static String reply(ObjectNode bounded) {
        return AiChatServiceImpl.deterministicQueryReply(bounded);
    }

    static List<Map<String, String>> answerMessages(List<Map<String, String>> first, String firstContent,
                                                    ObjectNode bounded) {
        return AiChatServiceImpl.queryAnswerMessages(first, firstContent, bounded);
    }
}
