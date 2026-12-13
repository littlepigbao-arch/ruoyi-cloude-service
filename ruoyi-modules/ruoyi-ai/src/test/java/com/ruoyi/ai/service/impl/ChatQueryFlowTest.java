package com.ruoyi.ai.service.impl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.AgentRunService;
import com.ruoyi.ai.agent.ControlledWriteService;
import com.ruoyi.ai.domain.AiConversation;
import com.ruoyi.ai.domain.AiMessage;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.domain.dto.ChatRequest;
import com.ruoyi.ai.domain.dto.ChatResponse;
import com.ruoyi.ai.domain.dto.WorkbookContext;
import com.ruoyi.ai.mapper.AiConversationMapper;
import com.ruoyi.ai.mapper.AiMessageMapper;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.service.LlmClient;
import com.ruoyi.ai.service.LlmResponse;
import com.ruoyi.ai.service.LlmUnavailableException;
import com.ruoyi.ai.service.PromptBuilder;
import com.ruoyi.common.core.context.SecurityContextHolder;
import com.ruoyi.common.core.domain.R;
import junit.framework.TestCase;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 2A 决策一：普通聊天有界两段式的真实编排测试。
 *
 * 仅在 DB / LLM / 安全上下文这些外部边界使用测试替身；PromptBuilder、WorkbookQueryService、
 * AiChatServiceImpl 的两段式编排与结果裁剪都是真实实现。不连数据库、不连模型。
 */
public class ChatQueryFlowTest extends TestCase {
    private static final PlatformTransactionManager MANAGER = new PlatformTransactionManager() {
        public TransactionStatus getTransaction(TransactionDefinition definition) { return null; }
        public void commit(TransactionStatus status) { }
        public void rollback(TransactionStatus status) { }
    };

    private Fixture fixture;

    protected void setUp() {
        SecurityContextHolder.setUserId("1");
        SecurityContextHolder.setUserName("tester");
        fixture = new Fixture();
    }

    // ---------------------------------------------------------------- fixtures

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
            book.put("snapshotTruncated", true);
            book.put("snapshotTruncatedReason", "manualSnapshot fallback");
        }
        return book;
    }

    private static ObjectNode source(boolean truncated) {
        ObjectNode source = obj().put("workbookId", 7L).put("branchId", 3L)
            .put("revision", "srv-rev-1").put("loadedRevision", "loaded-1");
        source.set("snapshot", snapshot(truncated));
        return source;
    }

    private static ChatRequest request() {
        ChatRequest request = new ChatRequest();
        request.setMessage("在 B 列查找 007");
        WorkbookContext context = new WorkbookContext();
        context.setWorkbookId(7L);
        context.setWorkbookName("测试工作簿");
        context.setActiveSheetName("Sheet1");
        request.setContext(context);
        return request;
    }

    private static final class Fixture {
        final FakeConversations conversations = new FakeConversations();
        final FakeWorkbooks workbooks = new FakeWorkbooks();
        final FakeMessages messages = new FakeMessages();
        final FakeLlm llm = new FakeLlm();
        final AiChatServiceImpl service = new AiChatServiceImpl();

        Fixture() {
            inject(service, "conversationMapper", conversations);
            inject(service, "workbookMapper", workbooks);
            inject(service, "messageMapper", messages);
            inject(service, "llmClient", llm);
            inject(service, "promptBuilder", new PromptBuilder());
            inject(service, "controlledWrites", new ControlledWriteService(null, null, null, null, MANAGER));
            inject(service, "agentRuns", new FakeRuns(source(false)));
            inject(service, "queryMaxCells", 2_000_000L);
            inject(service, "queryTimeoutMs", 3_000L);
        }

        ChatResponse chat(ChatRequest request) {
            R<ChatResponse> response = service.chat(request);
            assertNotNull(response);
            assertEquals("chat should not fail", 200, response.getCode());
            return response.getData();
        }
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field declared = target.getClass().getDeclaredField(field);
            declared.setAccessible(true);
            declared.set(target, value);
        } catch (Exception e) {
            throw new IllegalStateException("inject failed: " + field, e);
        }
    }

    private static final class FakeRuns extends AgentRunService {
        private final ObjectNode source;

        FakeRuns(ObjectNode source) {
            super(null, null, null, null, null, null, MANAGER);
            this.source = source;
        }

        @Override
        public ObjectNode readOnlySnapshot(long workbook, long user) {
            return source;
        }
    }

    private static final class FakeLlm extends LlmClient {
        final List<String> responses = new ArrayList<>();
        final List<List<Map<String, String>>> calls = new ArrayList<>();
        private int index;

        @Override
        public LlmResponse chat(List<Map<String, String>> messages) throws LlmUnavailableException {
            calls.add(new ArrayList<>(messages));
            if (index >= responses.size()) {
                throw new LlmUnavailableException("scripted model failure");
            }
            LlmResponse response = new LlmResponse();
            response.setContent(responses.get(index++));
            response.setPromptTokens(5);
            response.setCompletionTokens(5);
            response.setTotalTokens(10);
            response.setModel("fake-model");
            return response;
        }
    }

    private static final class FakeConversations implements AiConversationMapper {
        private AiConversation existing;

        public int insertConversation(AiConversation conversation) {
            existing = conversation;
            return 1;
        }

        public AiConversation selectByConvId(String conversationId) {
            return existing != null && existing.getConversationId().equals(conversationId) ? existing : null;
        }

        public int updateTime(String conversationId, String updateBy) { return 1; }
    }

    private static final class FakeWorkbooks implements AiWorkbookMapper {
        public int insertWorkbook(AiWorkbook workbook) { return 0; }
        public int updateWorkbook(AiWorkbook workbook) { return 0; }
        public List<AiWorkbook> selectListByUserId(Long userId) { return new ArrayList<>(); }
        public AiWorkbook selectById(Long workbookId, Long userId) {
            AiWorkbook workbook = new AiWorkbook();
            workbook.setWorkbookId(workbookId);
            workbook.setUserId(userId);
            workbook.setCurrentBranchId(3L);
            return workbook;
        }
        public AiWorkbook selectByIdForUpdate(Long workbookId, Long userId) { return selectById(workbookId, userId); }
        public int countByIdAndUserId(Long workbookId, Long userId) { return 1; }
        public int deleteById(Long workbookId, Long userId) { return 0; }
        public int countByNameAndUserId(String name, Long userId, Long excludeId) { return 0; }
        public int updateName(Long workbookId, Long userId, String name, String updateBy) { return 0; }
        public int updateVersionPointers(Long workbookId, Long userId, Long branchId, String headCommitId,
                                         String content, String contentHash, String updateBy) { return 0; }
    }

    private static final class FakeMessages implements AiMessageMapper {
        final List<AiMessage> inserted = new ArrayList<>();

        public int insertMessage(AiMessage message) {
            inserted.add(message);
            return 1;
        }

        public List<AiMessage> selectRecentByConvId(String conversationId, int limit) { return new ArrayList<>(); }
        public List<AiMessage> selectByConvId(String conversationId) { return inserted; }
    }

    // ---------------------------------------------------------------- cases

    public void testQueryRoundTripReturnsStructuredResultAndSecondAnswer() {
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");
        fixture.llm.responses.add("{\"reply\":\"第 2 行 B 列是 007\",\"actions\":[],\"needFeedback\":false}");

        ChatResponse response = fixture.chat(request());

        assertEquals("第 2 行 B 列是 007", response.getReply());
        assertNotNull(response.getQueryResult());
        assertEquals("COMPLETE", response.getQueryResult().path("status").asText());
        assertTrue(response.getQueryResult().path("complete").asBoolean());
        assertEquals("B2", response.getQueryResult().path("hits").get(0).path("address").asText());
        assertEquals("srv-rev-1", response.getQueryResult().path("source").path("revision").asText());
        assertNotNull(response.getActions());
        assertTrue(response.getActions().isEmpty());
        assertEquals("只允许一次查询往返", 2, fixture.llm.calls.size());
        String secondCall = fixture.llm.calls.get(1).toString();
        assertTrue(secondCall.contains("服务端已按条件执行查询"));
        assertTrue(secondCall.contains("B2"));
        // 第一段 system prompt 已带只读查询协议。
        assertTrue(fixture.llm.calls.get(0).toString().contains("只读查询协议"));
        assertEquals(2, fixture.messages.inserted.size());
    }

    public void testIncompleteQueryForcesExplicitUnfinishedWording() {
        inject(fixture.service, "agentRuns", new FakeRuns(source(true)));
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");
        fixture.llm.responses.add("{\"reply\":\"第 2 行 B 列是 007\",\"actions\":[]}");

        ChatResponse response = fixture.chat(request());

        assertTrue("必须显式写出查询未完成: " + response.getReply(),
            response.getReply().startsWith("查询未完成："));
        assertTrue(response.getReply().contains("SOURCE_TRUNCATED"));
        assertFalse(response.getQueryResult().path("complete").asBoolean());
        assertEquals(1, response.getQueryResult().path("hits").size());
    }

    public void testInvalidSpecDoesNotExecuteQueryOrCallModelAgain() {
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"like\",\"values\":[\"007\"]}}}");

        ChatResponse response = fixture.chat(request());

        assertTrue(response.getReply(), response.getReply().contains("查询未执行"));
        assertEquals("REJECTED", response.getQueryResult().path("status").asText());
        assertEquals("非法条件不得触发第二次模型调用", 1, fixture.llm.calls.size());
    }

    public void testSecondStageModelFailureKeepsQueryResult() {
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");

        ChatResponse response = fixture.chat(request());

        assertTrue(response.getReply(), response.getReply().contains("回答生成失败"));
        assertTrue(response.getReply(), response.getReply().contains("命中 1 条"));
        assertNotNull(response.getQueryResult());
        assertEquals(1, response.getQueryResult().path("hits").size());
        assertEquals(2, fixture.llm.calls.size());
    }

    public void testSecondStageRepeatedQueryIsNotExecuted() {
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"008\"]}}}");

        ChatResponse response = fixture.chat(request());

        assertEquals("最多一次查询往返", 2, fixture.llm.calls.size());
        assertTrue(response.getReply(), response.getReply().contains("查询完成"));
        assertEquals(1, response.getQueryResult().path("hits").size());
    }

    public void testNormalReplyStillWorksWithoutQuery() {
        fixture.llm.responses.add("{\"reply\":\"普通回答\",\"actions\":[],\"needFeedback\":false}");

        ChatResponse response = fixture.chat(request());

        assertEquals("普通回答", response.getReply());
        assertNull(response.getQueryResult());
        assertEquals(1, fixture.llm.calls.size());
    }

    public void testMissingWorkbookContextFallsBackWithoutQuery() {
        ChatRequest request = request();
        request.setContext(null);
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");

        ChatResponse response = fixture.chat(request);

        assertTrue(response.getReply(), response.getReply().contains("缺少工作簿上下文"));
        assertEquals("REJECTED", response.getQueryResult().path("status").asText());
        assertEquals(1, fixture.llm.calls.size());
    }

    public void testOlderClientVersionIsCalledOutDeterministically() {
        ChatRequest request = request();
        request.setLoadedRevision("old-loaded-revision");
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");
        fixture.llm.responses.add("{\"reply\":\"第 2 行 B 列是 007\",\"actions\":[]}");

        ChatResponse response = fixture.chat(request);

        assertTrue(response.getReply(), response.getReply().contains("基于服务器版本"));
        assertTrue(response.getReply(), response.getReply().contains("可能已过期"));
        assertFalse(response.getQueryResult().path("source").path("versionMatch").asBoolean());
        assertEquals("old-loaded-revision",
            response.getQueryResult().path("source").path("clientLoadedRevision").asText());
    }

    public void testMatchingClientVersionIsNotMisreported() {
        ChatRequest request = request();
        request.setLoadedRevision("loaded-1");
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");
        fixture.llm.responses.add("{\"reply\":\"第 2 行 B 列是 007\",\"actions\":[]}");

        ChatResponse response = fixture.chat(request);

        assertTrue(response.getQueryResult().path("source").path("versionMatch").asBoolean());
        assertFalse(response.getReply(), response.getReply().contains("可能已过期"));
    }

    public void testClientBranchMismatchRejectsQueryWithoutCallingModelAgain() {
        ChatRequest request = request();
        request.setBranchId(99L);
        fixture.llm.responses.add("{\"query\":{\"where\":{\"column\":{\"letter\":\"B\"},\"op\":\"equals\",\"values\":[\"007\"]}}}");

        ChatResponse response = fixture.chat(request);

        assertTrue(response.getReply(), response.getReply().contains("分支不一致"));
        assertEquals("REJECTED", response.getQueryResult().path("status").asText());
        assertEquals(1, fixture.llm.calls.size());
    }
}
