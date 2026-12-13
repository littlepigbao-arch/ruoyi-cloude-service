package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.lang.reflect.Field;
import java.util.Set;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 2A 决策二：只读查询的独立能力开关与写授权分流（纯离线）。
 * 不创建 run、不连库；create() 的授权分流由静态判定方法 + 计划准入共同覆盖。
 */
public class AgentRunAuthorizationContractTest extends TestCase {
    private static final PlatformTransactionManager MANAGER = new PlatformTransactionManager() {
        public TransactionStatus getTransaction(TransactionDefinition definition) { return null; }
        public void commit(TransactionStatus status) { }
        public void rollback(TransactionStatus status) { }
    };

    private static void inject(Object target, String field, Object value) {
        try {
            Field declared = target.getClass().getDeclaredField(field);
            declared.setAccessible(true);
            declared.set(target, value);
        } catch (Exception e) {
            throw new IllegalStateException("inject failed: " + field, e);
        }
    }

    private static AgentRunService service(boolean queryEnabled) {
        AgentWriteGuard guard = new AgentWriteGuard(null);
        inject(guard, "enabled", true);
        AgentRunService runs = new AgentRunService(null, guard, null, null, null, null, MANAGER);
        inject(runs, "queryRowsEnabled", queryEnabled);
        inject(runs, "readDisplay", false);
        inject(runs, "businessTools", true);
        return runs;
    }

    public void testWriteAuthorizationFieldsAreDetected() {
        ObjectNode empty = obj();
        assertFalse(AgentRunService.hasAnyWriteAuthorization(empty));
        assertFalse(AgentRunService.hasCompleteWriteAuthorization(empty));

        ObjectNode partial = obj();
        partial.set("writeScopes", arr());
        assertTrue(AgentRunService.hasAnyWriteAuthorization(partial));
        assertFalse("半套写授权必须判为不完整", AgentRunService.hasCompleteWriteAuthorization(partial));

        ObjectNode complete = obj();
        complete.set("writeScopes", arr());
        complete.put("expectedDraftVersion", 0).put("expectedBranchVersion", 1).put("loadedRevision", "hash");
        assertTrue(AgentRunService.hasAnyWriteAuthorization(complete));
        assertTrue(AgentRunService.hasCompleteWriteAuthorization(complete));
    }

    public void testQueryToolUsesIndependentSwitchNotWriteSwitch() {
        AgentRunService enabled = service(true);
        Set<String> tools = enabled.availableTools();
        assertTrue("只读开关开启时应提供 query_rows", tools.contains("query_rows"));
        assertFalse("受控写入关闭时 query_rows 仍可用（不复用写开关）", tools.contains("apply_actions"));
        assertFalse(tools.contains("write_result"));

        AgentRunService disabled = service(false);
        assertFalse("只读开关关闭时应移除 query_rows", disabled.availableTools().contains("query_rows"));
    }

    public void testReadOnlyPlanClassificationIsIndependentOfAuthorization() {
        JsonNode readOnly = parse("{\"steps\":[{\"tool\":\"query_rows\"}]}");
        assertTrue(AgentPlan.isReadOnlyPlan(readOnly));
        JsonNode write = parse("{\"steps\":[{\"tool\":\"query_rows\"},{\"tool\":\"apply_actions\"}]}");
        assertFalse(AgentPlan.isReadOnlyPlan(write));
    }
}
