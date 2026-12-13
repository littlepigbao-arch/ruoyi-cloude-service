package com.ruoyi.ai.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.AgentRunService;
import com.ruoyi.ai.agent.WriteManifest;
import com.ruoyi.common.core.context.SecurityContextHolder;
import com.ruoyi.common.core.domain.R;
import junit.framework.TestCase;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * P1-3：POST /ai/chat/query 的分页/失效/只读契约（离线）。
 * 真实内核 + 真实 AiChatServiceImpl.query 编排；LLM/DB 不参与。
 */
public class ChatQueryApiContractTest extends TestCase {
    private static final PlatformTransactionManager MANAGER = new PlatformTransactionManager() {
        public TransactionStatus getTransaction(TransactionDefinition definition) { return null; }
        public void commit(TransactionStatus status) { }
        public void rollback(TransactionStatus status) { }
    };

    private static void text(ObjectNode cellData, int row, int col, String value) {
        ObjectNode line = obj();
        line.set(String.valueOf(col), obj().put("v", value).put("t", 1));
        cellData.set(String.valueOf(row), line);
    }

    private static ObjectNode duplicateFixture(int count) {
        ObjectNode book = obj().put("id", "wb");
        ObjectNode sheet = obj().put("id", "s").put("name", "重复").put("rowCount", count + 2).put("columnCount", 2);
        ObjectNode cells = obj();
        text(cells, 0, 0, "编号");
        for (int row = 1; row <= count; row++) text(cells, row, 0, "DUP");
        sheet.set("cellData", cells);
        ObjectNode sheets = obj();
        sheets.set("s", sheet);
        book.set("sheets", sheets);
        book.set("sheetOrder", arr().add("s"));
        return book;
    }

    private static ObjectNode spec(int pageSize) {
        ObjectNode spec = (ObjectNode) parse("{\"where\":{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"DUP\"]}}");
        spec.put("pageSize", pageSize);
        return spec;
    }

    private static List<String> addresses(JsonNode page) {
        List<String> result = new ArrayList<>();
        for (JsonNode hit : page.path("hits")) result.add(hit.path("address").asText());
        return result;
    }

    public void testThreePagesWithoutGapsOrDuplicatesAndReadOnly() throws Exception {
        ObjectNode snapshot = duplicateFixture(45);
        String before = WriteManifest.digest(snapshot);
        List<String> all = new ArrayList<>();
        ObjectNode first = AiChatServiceImpl.executeQueryPage(snapshot, "rev-1", spec(20), 2_000_000, 3_000);
        all.addAll(addresses(first));
        ObjectNode secondSpec = spec(20);
        secondSpec.put("cursor", first.path("pages").path("nextCursor").asText());
        ObjectNode second = AiChatServiceImpl.executeQueryPage(snapshot, "rev-1", secondSpec, 2_000_000, 3_000);
        all.addAll(addresses(second));
        ObjectNode thirdSpec = spec(20);
        thirdSpec.put("cursor", second.path("pages").path("nextCursor").asText());
        ObjectNode third = AiChatServiceImpl.executeQueryPage(snapshot, "rev-1", thirdSpec, 2_000_000, 3_000);
        all.addAll(addresses(third));

        assertEquals(45L, first.path("totals").path("matched").asLong());
        assertEquals(20, first.path("hits").size());
        assertEquals(20, second.path("hits").size());
        assertEquals(5, third.path("hits").size());
        assertEquals(45, all.size());
        Set<String> unique = new LinkedHashSet<>(all);
        assertEquals("分页不得重复/遗漏", 45, unique.size());
        List<String> expected = new ArrayList<>();
        for (int row = 2; row <= 46; row++) expected.add("A" + row);
        assertEquals(expected, all);
        assertEquals("查询必须只读", before, WriteManifest.digest(snapshot));
    }

    public void testCursorStaleAndInvalidAreRejectedWithKernelMessage() throws Exception {
        ObjectNode snapshot = duplicateFixture(45);
        ObjectNode first = AiChatServiceImpl.executeQueryPage(snapshot, "rev-1", spec(20), 2_000_000, 3_000);
        ObjectNode stale = spec(20);
        stale.put("cursor", first.path("pages").path("nextCursor").asText());
        try {
            AiChatServiceImpl.executeQueryPage(snapshot, "rev-2", stale, 2_000_000, 3_000);
            fail("来源变化后 cursor 必须失效");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_CURSOR_STALE"));
        }
        ObjectNode changed = spec(20);
        changed.put("cursor", first.path("pages").path("nextCursor").asText());
        changed.set("where", parse("{\"column\":{\"letter\":\"A\"},\"op\":\"equals\",\"values\":[\"OTHER\"]}"));
        try {
            AiChatServiceImpl.executeQueryPage(snapshot, "rev-1", changed, 2_000_000, 3_000);
            fail("条件变化后 cursor 必须失效");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_CURSOR_INVALID"));
        }
    }

    public void testInvalidSpecIsRejected() throws Exception {
        ObjectNode invalid = (ObjectNode) parse("{\"where\":{\"column\":{\"letter\":\"A\"},\"op\":\"like\",\"values\":[\"x\"]}}");
        try {
            AiChatServiceImpl.executeQueryPage(duplicateFixture(3), "rev-1", invalid, 2_000_000, 3_000);
            fail("未注册运算符必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("QUERY_SPEC_INVALID"));
        }
    }

    public void testQueryServiceReturnsBoundedShapeAndUnifiedWorkbookError() throws Exception {
        SecurityContextHolder.setUserId("1");
        SecurityContextHolder.setUserName("query-test");
        AiChatServiceImpl service = new AiChatServiceImpl();
        inject(service, "agentRuns", new FakeRuns(source(false)));
        inject(service, "queryMaxCells", 2_000_000L);
        inject(service, "queryTimeoutMs", 3_000L);

        R<ObjectNode> ok = service.query(7L, spec(20));
        assertEquals(ok.getMsg(), 200, ok.getCode());
        assertEquals("COMPLETE", ok.getData().path("status").asText());
        assertTrue(ok.getData().path("complete").asBoolean());
        assertTrue(ok.getData().has("totals"));
        assertTrue(ok.getData().has("pages"));
        assertTrue(ok.getData().has("hits"));
        assertTrue(ok.getData().has("source"));
        assertTrue(ok.getData().has("rules"));
        assertFalse("网络响应不应包含 sheets 覆盖明细", ok.getData().has("sheets"));

        AiChatServiceImpl missing = new AiChatServiceImpl();
        inject(missing, "agentRuns", new FakeRuns(null));
        inject(missing, "queryMaxCells", 2_000_000L);
        inject(missing, "queryTimeoutMs", 3_000L);
        R<ObjectNode> unavailable = missing.query(7L, spec(20));
        assertEquals(409, unavailable.getCode());
        assertEquals("AI_WORKBOOK_UNAVAILABLE: 工作簿不存在或无权访问", unavailable.getMsg());
    }

    private static ObjectNode source(boolean truncated) {
        ObjectNode source = obj().put("revision", "rev-1");
        source.set("snapshot", duplicateFixture(45));
        return source;
    }

    private static final class FakeRuns extends AgentRunService {
        private final ObjectNode source;

        FakeRuns(ObjectNode source) {
            super(null, null, null, null, null, null, MANAGER);
            this.source = source;
        }

        @Override
        public ObjectNode readOnlySnapshot(long workbook, long user) {
            if (source == null) throw new IllegalArgumentException(AgentRunService.WORKBOOK_UNAVAILABLE);
            return source;
        }
    }

    private static void inject(Object target, String field, Object value) throws Exception {
        Field declared = target.getClass().getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(target, value);
    }
}
