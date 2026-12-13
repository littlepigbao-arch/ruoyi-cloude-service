package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import junit.framework.TestCase;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.ruoyi.ai.agent.AgentJson.*;

public class AgentTaskTimeoutMysqlTest extends TestCase {
    private A1TestFixture fixture;
    private String id;
    private long workbook;
    private ObjectNode beat;

    @Override protected void setUp() throws Exception {
        fixture = new A1TestFixture();
        A1TestFixture.inject(fixture.guard, "enabled", true);
        A1TestFixture.inject(fixture.runs, "timeoutMs", 60000L);
        A1TestFixture.inject(fixture.runs, "complexTimeoutMs", 1800000L);
        workbook = fixture.seed("{\"sheets\":{}}");
        ObjectNode workspace = fixture.runs.workspace(workbook, 1);
        ObjectNode run = fixture.runs.create(obj().put("goal", "测试租约").put("requestId", UUID.randomUUID().toString())
            .put("workbookId", workbook).put("branchId", workspace.path("branchId").asLong())
            .put("expectedRevision", text(workspace, "revision")), 1);
        id = text(run, "runId");
        beat = obj().put("lightweight", true).put("fencingToken", run.path("fencingToken").asLong());
        assertEquals(60000L, run.path("deadline").asLong() - run.path("startedAt").asLong());
    }

    @Override protected void tearDown() {
        try {
            fixture.runs.cancel(id, 1);
        } finally {
            fixture.runs.destroy();
            fixture.close();
        }
    }

    public void testHeartbeatDoesNotWaitForWorkbookOrRunLockOrRewriteState() {
        fixture.db.update("update ai_agent_lease set expires_at=? where run_id=?", System.currentTimeMillis() + 30000, id);
        ObjectNode before = fixture.runs.get(id, 1);
        ExecutorService client = Executors.newSingleThreadExecutor();
        try {
            fixture.tx.execute(tx -> {
                fixture.guard.lock(workbook, 1L);
                new AgentStore(fixture.db).locked(id);
                long start = System.currentTimeMillis();
                Future<ObjectNode> future = client.submit(() -> fixture.runs.heartbeat(id, 1, beat));
                try {
                    ObjectNode result = future.get(5, TimeUnit.SECONDS);
                    assertTrue(result.path("expiresAt").asLong() >= start + 120000);
                    assertEquals(id, text(result, "runId"));
                    assertFalse(result.has("goal"));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return null;
            });
        } finally {
            client.shutdownNow();
        }
        assertEquals(before, fixture.runs.get(id, 1));
        beat.remove("lightweight");
        assertEquals("测试租约", text(fixture.runs.heartbeat(id, 1, beat), "goal"));
    }

    public void testRejectsWrongOwnerFenceExpiredAndTerminalRun() {
        reject(2, beat);
        reject(1, beat.deepCopy().put("fencingToken", beat.path("fencingToken").asLong() + 1));
        fixture.db.update("update ai_agent_lease set expires_at=1 where run_id=?", id);
        reject(1, beat);
        assertEquals(1L, fixture.db.queryForObject("select expires_at from ai_agent_lease where run_id=?", Long.class, id).longValue());
        fixture.runs.cancel(id, 1);
        reject(1, beat);
    }

    private void reject(long user, ObjectNode request) {
        try {
            fixture.runs.heartbeat(id, user, request);
            fail("Renewed invalid lease");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }
}
