package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import junit.framework.TestCase;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Pure concurrency contract; no database, model or service startup. */
public class AgentPlanningDispatcherTest extends TestCase {
    public void testBlockedModelLeavesDispatcherNonBlockingAndBounded() throws Exception {
        AgentPlanningDispatcher dispatcher=new AgentPlanningDispatcher(1,1);
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1),done=new CountDownLatch(2);
        AtomicInteger calls=new AtomicInteger();
        try {
            assertTrue(dispatcher.submit(()->{started.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}calls.incrementAndGet();done.countDown();}));
            assertTrue("first model task did not start",started.await(3,TimeUnit.SECONDS));
            long before=System.nanoTime();
            assertTrue(dispatcher.submit(()->{calls.incrementAndGet();done.countDown();}));
            assertFalse("full queue must refuse a third model call",dispatcher.submit(()->calls.incrementAndGet()));
            assertTrue("submission blocked on model",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before)<1000);
            release.countDown();
            assertTrue("accepted work did not finish",done.await(3,TimeUnit.SECONDS));
            assertEquals(2,calls.get());
        } finally {release.countDown();dispatcher.close();}
    }
    public void testClosedDispatcherCannotAcceptModelCall() {
        AgentPlanningDispatcher dispatcher=new AgentPlanningDispatcher(1,1);
        dispatcher.close();
        assertFalse(dispatcher.submit(()->fail("closed dispatcher ran work")));
    }
    public void testStaleQueuedPlanningCannotStartModelCall() {
        long now=1000L;
        ObjectNode queued=AgentJson.obj().put("runId","r").put("userId",7).put("fencingToken",3).put("planningToken","token").put("status","PLANNING").put("deadline",2000);
        assertTrue(AgentRunService.planningStillCurrent(queued,queued,now));
        assertTrue(AgentRunService.planningStillCurrent(AgentJson.parse(queued.toString()),queued,now));
        ObjectNode paused=queued.deepCopy().put("status","PAUSED");
        assertFalse(AgentRunService.planningStillCurrent(paused,queued,now));
        ObjectNode replaced=queued.deepCopy().put("planningToken","replacement");
        assertFalse(AgentRunService.planningStillCurrent(replaced,queued,now));
        ObjectNode fenced=queued.deepCopy().put("fencingToken",4);
        assertFalse(AgentRunService.planningStillCurrent(fenced,queued,now));
        assertFalse(AgentRunService.planningStillCurrent(queued,queued,2000));
        ObjectNode noDeadline=queued.deepCopy();noDeadline.remove("deadline");
        assertFalse(AgentRunService.planningStillCurrent(noDeadline,queued,now));
    }

    public void testPlanningJobDoesNotRetainSnapshotOrNonPromptState() {
        ObjectNode run=(ObjectNode)AgentJson.parse("{\"runId\":\"r\",\"userId\":7,\"fencingToken\":3,\"planningToken\":\"token\","
            + "\"constraints\":[\"E column\"],\"completedSteps\":[],\"outputs\":{\"secret\":true},\"initialSnapshot\":{},"
            + "\"expectedSnapshot\":{\"sheets\":{\"sheet\":{\"name\":\"Orders\",\"cellData\":{\"100\":{\"0\":{\"v\":\"outside sample\"}}}}}}}");
        ObjectNode job=AgentRunService.planningJob(run);
        assertFalse(job.has("expectedSnapshot"));
        assertFalse(job.has("initialSnapshot"));
        assertFalse(job.has("outputs"));
        assertFalse(job.toString().contains("outside sample"));
        assertEquals("sheet",job.path("catalog").get(0).path("sheetId").asText());
        assertEquals(101,job.path("catalog").get(0).path("lastRow").asInt());
        assertEquals("E column",job.path("constraints").get(0).asText());
        ((ObjectNode)run.path("expectedSnapshot").path("sheets").path("sheet")).put("name","Modified");
        assertEquals("Orders",job.path("catalog").get(0).path("name").asText());
    }

    public void testEventsCheckOwnershipBeforeQueryingBoundedLedger() {
        List<List<Object>> pages=new ArrayList<>();
        JdbcTemplate jdbc=new JdbcTemplate(new DriverManagerDataSource()){
            @Override
            public List<Map<String,Object>> queryForList(String sql,Object... args){
                assertEquals("select user_id,workbook_id from ai_agent_run where run_id=?",sql);
                if("missing".equals(args[0]))return Collections.emptyList();
                Map<String,Object> run=new HashMap<>();
                run.put("user_id",7L);
                run.put("workbook_id",42L);
                return Collections.singletonList(run);
            }

            @Override
            public <T> List<T> queryForList(String sql,Class<T> type,Object... args){
                assertEquals("select event_json from ai_agent_event where run_id=? and sequence_no>? order by sequence_no limit 200",sql);
                pages.add(Arrays.asList(args));
                return Collections.singletonList(type.cast("{\"sequence\":9,\"type\":\"PLAN_READY\"}"));
            }
        };
        AgentRunService runs=new AgentRunService(new AgentStore(jdbc),null,null,null,null,null,
            new DataSourceTransactionManager(jdbc.getDataSource()));
        try{
            assertEventDenied(runs,"r",8,"任务不存在或无权访问");
            assertEventDenied(runs,"missing",7,"任务不存在");
            assertTrue(pages.isEmpty());
            List<JsonNode> first=runs.events("r",7,-100);
            assertEquals("PLAN_READY",first.get(0).path("type").asText());
            runs.events("r",7,9);
            assertEquals(Arrays.asList(Arrays.asList("r",0L),Arrays.asList("r",9L)),pages);
        }finally{
            runs.destroy();
        }
    }

    public void testSchedulerSkipsOnlyTheRecordedLeaseLossWithoutCallOrSpecialKind() {
        String message="浏览器断线或租约过期；重新加载草稿后恢复，不能重放未知写入";
        assertTrue(AgentRunService.alreadyPausedWithoutCall(AgentJson.arr().add(message).toString()));
        assertFalse(AgentRunService.alreadyPausedWithoutCall(AgentJson.arr().add(message).add("CLAIMED").toString()));
        assertFalse(AgentRunService.alreadyPausedWithoutCall(AgentJson.arr().add(message).add(2).toString()));
        assertFalse(AgentRunService.alreadyPausedWithoutCall(AgentJson.arr().add(message).add("BATCH_WRITE").toString()));
        assertFalse(AgentRunService.alreadyPausedWithoutCall(AgentJson.arr().add("Other pause reason").toString()));
        assertFalse(AgentRunService.alreadyPausedWithoutCall(null));
    }

    private static void assertEventDenied(AgentRunService runs,String id,long user,String message) {
        try{
            runs.events(id,user,0);
            fail("Unauthorized events were returned");
        }catch(IllegalArgumentException e){
            assertEquals(message,e.getMessage());
        }
    }
}
