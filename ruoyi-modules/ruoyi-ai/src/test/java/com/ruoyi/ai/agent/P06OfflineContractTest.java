package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * P06 可纯离线覆盖的判定：重复 claim 不重放、陈旧计划响应不能提交。
 * run/lease/receipt 的状态机需要隔离库，见 P06ReceiptStopReplanIT。
 */
public class P06OfflineContractTest extends TestCase {
    public void testRepeatClaimNeverReplays() {
        ObjectNode call = obj().put("callId", "c1").put("status", "CLAIMED");
        ObjectNode reply = ControlledWriteService.repeatClaimReply(call);
        assertEquals("c1", reply.path("callId").asText());
        assertFalse("重复 claim 不得重放", reply.path("replayAllowed").asBoolean(true));
        try {
            ControlledWriteService.repeatClaimReply(obj().put("callId", "c2").put("status", "SUCCEEDED"));
            fail("非 CLAIMED 调用不得重放");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("RESULT_UNKNOWN"));
        }
    }

    public void testStalePlanningResponseCannotCommitPlan() {
        long now = 1_000_000L;
        ObjectNode persisted = obj().put("runId", "r1").put("userId", 1).put("status", "PLANNING")
            .put("planningToken", "tok-1").put("fencingToken", 2).put("deadline", now + 10_000);
        ObjectNode dispatched = persisted.deepCopy();
        assertTrue("同 token/fence/截止时间才允许提交", AgentRunService.planningStillCurrent(persisted, dispatched, now));

        ObjectNode staleToken = persisted.deepCopy();
        staleToken.put("planningToken", "tok-2");
        assertFalse("旧 planning token 不得提交", AgentRunService.planningStillCurrent(persisted, staleToken, now));

        ObjectNode staleFence = persisted.deepCopy();
        staleFence.put("fencingToken", 3);
        assertFalse("旧 fencing token 不得提交", AgentRunService.planningStillCurrent(persisted, staleFence, now));

        ObjectNode expired = persisted.deepCopy();
        expired.put("deadline", now - 1);
        assertFalse("过期计划响应不得提交", AgentRunService.planningStillCurrent(expired, dispatched, now));

        ObjectNode cancelled = persisted.deepCopy();
        cancelled.put("status", "CANCELLED");
        assertFalse("已取消 run 不得提交计划", AgentRunService.planningStillCurrent(cancelled, dispatched, now));
    }
}
