package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.util.ContentHashUtils;
import junit.framework.TestCase;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * C4-A 只读结果列表（失败先行）：预览列表与 B9 写回候选彻底解耦。
 * 覆盖：chunked 大制品零 chunks 依赖仍可列出、inline 仅计数、写回原预算零放宽、归属/分支/状态/revision/写步骤
 * 资格门、仅 ai.agent.enabled 门禁、列表路径零物化（静态断言）。
 */
public class ReadOnlyResultListMysqlTest extends TestCase {
    private A1TestFixture f; private AgentStore store; private ControlledWriteService writes;
    private ObjectNode snapshot; private long book; private long branch; private String revision;

    protected void setUp() throws Exception {
        assertTrue("C4-A requires the prepared isolated schema", Boolean.getBoolean("a1.schema.prepared"));
        f=new A1TestFixture(); store=new AgentStore(f.db);
        writes=new ControlledWriteService(store,f.guard,f.workbooks,f.versions,f.tx.getTransactionManager());
        // 仅总开关 ai.agent.enabled 打开；受控写入/ B8 / B9 三个开关全部保持关闭。
        A1TestFixture.inject(f.guard,"enabled",true);
        A1TestFixture.inject(writes,"enabled",false);
        A1TestFixture.inject(writes,"b8EffectEnabled",false);
        A1TestFixture.inject(writes,"b9ResultEnabled",false);
        snapshot=(ObjectNode)parse("{\"id\":\"p\",\"sheetOrder\":[\"s\",\"out\"],\"sheets\":{"
            +"\"s\":{\"id\":\"s\",\"name\":\"Source\",\"rowCount\":6,\"columnCount\":6,\"cellData\":{"
            +"\"0\":{\"0\":{\"v\":\"Name\"},\"1\":{\"v\":\"Amount\"}},\"1\":{\"0\":{\"v\":\"A\"},\"1\":{\"v\":7}},"
            +"\"2\":{\"0\":{\"v\":\"B\"},\"1\":{\"v\":9}}}},"
            +"\"out\":{\"id\":\"out\",\"name\":\"Result\",\"rowCount\":6,\"columnCount\":6,\"cellData\":{}}}}");
        book=f.seed(snapshot.toString());ObjectNode ws=f.runs.workspace(book,1);
        branch=ws.path("branchId").asLong();revision=ws.path("revision").asText();
        assertEquals(hash(snapshot),revision);
    }

    // ---------- 构造：run / 制品直接入库（刻意不写 chunk 行） ----------
    private ArrayNode tools(String... names){ArrayNode a=arr();for(String name:names)a.add(obj().put("tool",name));return a;}
    private String runIn(long runBranch,String kind,String status,ArrayNode planTools,ArrayNode completedTools,boolean lastControlled){
        String id=UUID.randomUUID().toString();
        ObjectNode state=obj().put("runId",id).put("userId",1L).put("workbookId",book).put("branchId",runBranch).put("revision",revision)
            .put("status",status).put("goal","只读分析 "+id.substring(0,8)).put("version",0).put("eventSeq",0).put("kind",kind);
        state.set("plan",obj().set("steps",planTools));state.set("completedSteps",completedTools);
        if(lastControlled)state.set("lastControlledResult",obj().put("callId","call-"+id.substring(0,8)));
        f.db.update("insert into ai_agent_run(run_id,user_id,workbook_id,branch_id,request_id,request_hash,status,state_json,row_version,updated_at,created_at) values(?,?,?,?,?,?,?,?,0,now(3),now(3))",
            id,1,book,runBranch,UUID.randomUUID().toString(),hash(state),status,state.toString());
        return id;
    }
    private String completedReadRun(){return runIn(branch,"PLAN_AGENT","COMPLETED",tools("build_dataset"),arr(),false);}
    /** chunked 制品的 content_json 只保留骨架（rows 已空），列名从这里取；字节开销与行数无关。 */
    private String skeleton(String... columns){
        ArrayNode cols=arr();for(String column:columns)cols.add(column);
        ObjectNode data=obj();data.set("columns",cols);data.set("rows",arr());
        ObjectNode s=obj().put("artifactEnvelopeVersion",2).put("dataDigest","skeleton-digest").put("lineageDigest","skeleton-lineage");
        s.set("data",data);
        return s.toString();
    }
    /** 700×1 inline 封装：只用于证明 inline 候选仅计数、列表路径绝不读取该列内容。 */
    private String inlineEnvelope(int rows){
        ArrayNode dataRows=arr();for(int i=0;i<rows;i++)dataRows.add(obj().put("金额",i));
        ObjectNode data=obj();data.set("columns",arr().add("金额"));data.set("rows",dataRows);
        ObjectNode e=obj().put("artifactEnvelopeVersion",2).put("dataDigest","inline-digest").put("lineageDigest","inline-lineage");
        e.set("data",data);e.set("lineage",arr());
        return e.toString();
    }
    private String artifact(String runId,String storage,int rowCount,String sourceRevision,String status,String expiresAt,String contentJson){
        String id=UUID.randomUUID().toString();
        f.db.update("insert into ai_analysis_artifact(artifact_id,run_id,user_id,source_revision,content_json,workbook_id,branch_id,storage_kind,row_count,byte_size,content_hash,lineage_json,expires_at,status,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,now(3))",
            id,runId,1,sourceRevision,contentJson,book,branch,storage,rowCount,0L,ContentHashUtils.sha256(""),null,expiresAt,status);
        return id;
    }
    private String chunked(String runId,int rowCount){return artifact(runId,"chunked",rowCount,revision,"ACTIVE",null,skeleton("序号","名称","数量","金额","备注"));}
    private ObjectNode list(){return writes.readOnlyResults(book,1);}
    private ArrayNode items(){return (ArrayNode)list().path("items");}
    private IllegalArgumentException reject(Runnable action){
        try{action.run();fail("只读结果列表接受了不合格请求");}
        catch(IllegalArgumentException expected){assertNotNull(expected.getMessage());return expected;}
        throw new IllegalStateException("unreachable");
    }
    private static boolean contains(ArrayNode items,String resultRef){
        for(JsonNode item:items)if(resultRef.equals(item.path("selection").path("resultRef").asText()))return true;
        return false;
    }

    // ---------- T1：零 chunks 依赖 ----------
    public void testT1Chunked12000ListedWithoutAnyChunkRow(){
        String run=completedReadRun();String id=chunked(run,12000);
        assertEquals(0,f.db.queryForObject("select count(*) from ai_analysis_artifact_chunk where artifact_id=?",Integer.class,id).intValue());
        ObjectNode out=list();ArrayNode items=(ArrayNode)out.path("items");
        assertEquals("零 chunks 依赖：未落任何分块也必须列出 chunked 制品",1,items.size());
        ObjectNode item=(ObjectNode)items.get(0);
        assertEquals(12001,item.path("rowCount").asInt());           // 含表头口径
        assertEquals(5,item.path("columnCount").asInt());
        assertEquals(5,item.path("columns").size());
        assertEquals("序号",item.path("columns").get(0).asText());
        assertEquals("只读分析 "+run.substring(0,8),item.path("goal").asText());
        ObjectNode selection=(ObjectNode)item.path("selection");
        assertEquals("selection 仅含来源三字段",3,selection.size());
        assertTrue(selection.has("sourceRunId"));assertTrue(selection.has("resultRef"));assertTrue(selection.has("sourceRevision"));
        assertFalse("selection 不得包含内容摘要字段",selection.has("dataDigest"));
        assertFalse("selection 不得包含沿袭摘要字段",selection.has("lineageDigest"));
        assertEquals(run,selection.path("sourceRunId").asText());
        assertEquals(id,selection.path("resultRef").asText());
        assertEquals(revision,selection.path("sourceRevision").asText());
        assertEquals(0,out.path("excluded").path("inline").asInt());
        assertEquals(1,out.path("excluded").path("totalCandidates").asInt());
    }

    // ---------- T2：inline 仅计数 ----------
    public void testT2InlineCandidateCountedButNeverListed(){
        String run=completedReadRun();
        String inline=artifact(run,"inline",700,revision,"ACTIVE",null,inlineEnvelope(700));
        String big=chunked(run,12000);
        ObjectNode out=list();ArrayNode items=(ArrayNode)out.path("items");
        assertEquals(1,items.size());assertTrue(contains(items,big));assertFalse(contains(items,inline));
        assertEquals(1,out.path("excluded").path("inline").asInt());
        assertEquals(2,out.path("excluded").path("totalCandidates").asInt());
    }

    // ---------- T2b：inline 排除计数只在元数据资格校验通过后执行 ----------
    public void testT2bInlineExclusionCountsOnlyQualifiedCandidates(){
        String runA=completedReadRun();
        artifact(runA,"inline",700,revision,"EXPIRED",null,inlineEnvelope(700));
        artifact(runA,"inline",700,revision,"INVALIDATED",null,inlineEnvelope(700));
        artifact(runA,"inline",700,revision,"ACTIVE","2020-01-01 00:00:00",inlineEnvelope(700));
        String staleDependency=artifact(runA,"inline",700,revision,"ACTIVE",null,inlineEnvelope(700));
        long workbookVersion=f.db.queryForObject("select version from ai_workbook where workbook_id=?",Long.class,book);
        f.db.update("insert into ai_analysis_artifact_dependency(artifact_id,source_revision,source_version,source_draft_version,dependency_kind,rule_version,created_at) values(?,?,?,?,?,?,now(3))",
            staleDependency,revision,workbookVersion+100L,null,"dataset_source","c1c-v1");
        artifact(runA,"inline",700,revision,"ACTIVE",null,inlineEnvelope(700));   // run A 唯一合格 inline
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("unregistered_tool"),arr(),false),"inline",700,revision,"ACTIVE",null,inlineEnvelope(700));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("build_dataset"),tools("build_dataset","apply_actions"),false),"inline",700,revision,"ACTIVE",null,inlineEnvelope(700));
        ObjectNode out=list();ArrayNode items=(ArrayNode)out.path("items");
        assertEquals("过期/失效/TTL 过期/依赖失效/未知计划工具/已完成写步骤的 inline 均不得计入排除统计",1,out.path("excluded").path("inline").asInt());
        assertEquals("inline 永不入列表",0,items.size());
    }

    // ---------- T3：写回列表原预算零放宽 ----------
    public void testT3WriteBackListKeepsOriginalBudgetAndStillSelectsSmallResults() throws Exception {
        String run=completedReadRun();String big=chunked(run,12000);
        // 真实工具产出的小数据集（3 行 → inline）保持写回可选，证明写回口径未被改动。
        new AgentTools(store).execute(store.get(run),"build_dataset",
            obj().put("sheetId","s").put("range","A1:B3").put("headerRow",true).put("includeHidden",true)
                .put("includeFiltered",true).put("formulaPolicy","reject"),snapshot);
        A1TestFixture.inject(writes,"enabled",true);
        A1TestFixture.inject(writes,"b8EffectEnabled",true);
        A1TestFixture.inject(writes,"b9ResultEnabled",true);
        ArrayNode writeBack=writes.resultArtifacts(book,1);
        assertEquals("原写回列表只保留 ≤1000 格的小结果",1,writeBack.size());
        assertFalse("12k chunked 制品仍被原预算拒绝",big.equals(writeBack.get(0).path("selection").path("resultRef").asText()));
        // 只读列表仍提供 12k，且不把 inline 小结果算进 items。
        ArrayNode readOnly=items();
        assertEquals(1,readOnly.size());assertTrue(contains(readOnly,big));
        assertEquals(1,list().path("excluded").path("inline").asInt());
    }

    // ---------- T4：他人 / 他工作簿 / 他分支不可见 ----------
    public void testT4ForeignUserWorkbookAndBranchInvisible(){
        String run=completedReadRun();String id=chunked(run,12000);
        IllegalArgumentException foreign=reject(()->writes.readOnlyResults(book,2));
        assertFalse("拒绝不得泄露制品存在性",foreign.getMessage().contains(id));
        reject(()->writes.readOnlyResults(book+9999L,1));
        f.db.update("insert into ai_workbook_branch(workbook_id,branch_name,owner_user_id,created_time,update_time) values(?,'feature',1,now(3),now(3))",book);
        long otherBranch=f.db.queryForObject("select max(branch_id) from ai_workbook_branch where workbook_id=?",Long.class,book);
        String otherRun=runIn(otherBranch,"PLAN_AGENT","COMPLETED",tools("build_dataset"),arr(),false);
        String otherArtifact=artifact(otherRun,"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        ArrayNode items=items();
        assertTrue(contains(items,id));
        assertFalse("其他分支的运行结果不得进入当前分支列表",contains(items,otherArtifact));
    }

    // ---------- T5：失效态 / revision 变化 / 依赖失效 ----------
    public void testT5ExpiredInvalidatedStaleRevisionAndStaleDependencyExcluded(){
        String run=completedReadRun();
        artifact(run,"chunked",12000,revision,"EXPIRED",null,skeleton("金额"));
        artifact(run,"chunked",12000,revision,"INVALIDATED",null,skeleton("金额"));
        artifact(run,"chunked",12000,"revision-from-an-older-version","ACTIVE",null,skeleton("金额"));
        artifact(run,"chunked",12000,revision,"ACTIVE","2020-01-01 00:00:00",skeleton("金额"));
        String staleDependency=artifact(run,"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        long workbookVersion=f.db.queryForObject("select version from ai_workbook where workbook_id=?",Long.class,book);
        f.db.update("insert into ai_analysis_artifact_dependency(artifact_id,source_revision,source_version,source_draft_version,dependency_kind,rule_version,created_at) values(?,?,?,?,?,?,now(3))",
            staleDependency,revision,workbookVersion+100L,null,"dataset_source","c1c-v1");
        assertEquals("EXPIRED/INVALIDATED/旧 revision/TTL 过期/依赖失效 全部不得进入列表",0,items().size());
    }

    // ---------- T6：非只读运行不得进入列表 ----------
    public void testT6NonCompletedOrWritingRunsExcluded(){
        artifact(runIn(branch,"PLAN_AGENT","EXECUTING",tools("build_dataset"),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("build_dataset","write_result"),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("apply_actions"),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("unregistered_tool"),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",arr(),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("build_dataset"),tools("build_dataset","apply_actions"),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"CONTROLLED_WRITE","COMPLETED",tools("build_dataset"),arr(),false),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        artifact(runIn(branch,"PLAN_AGENT","COMPLETED",tools("build_dataset"),arr(),true),"chunked",12000,revision,"ACTIVE",null,skeleton("金额"));
        assertEquals(0,items().size());
    }

    // ---------- T7：仅总开关门禁 ----------
    public void testT7MasterSwitchOffRejects() throws Exception {
        String run=completedReadRun();chunked(run,12000);
        A1TestFixture.inject(f.guard,"enabled",false);
        IllegalArgumentException blocked=reject(()->writes.readOnlyResults(book,1));
        assertTrue("必须结构化拒绝："+blocked.getMessage(),blocked.getMessage().contains("AI_CAPABILITY_BLOCKED"));
    }

    // ---------- T9：列表路径零物化（静态白盒） ----------
    public void testT9ReadOnlyListPathNeverMaterializesArtifacts(){
        String source;
        try{source=new String(Files.readAllBytes(Paths.get(System.getProperty("a1.module"),"src","main","java","com","ruoyi","ai","agent","ControlledWriteService.java")),StandardCharsets.UTF_8);}
        catch(java.io.IOException e){throw new IllegalStateException(e);}
        int from=source.indexOf("C4-A read-only result list");
        int to=source.indexOf("C4-A read-only result list end");
        assertTrue("只读列表代码段必须有标记边界",from>=0&&to>from);
        String block=source.substring(from,to);
        for(String forbidden:Arrays.asList("artifactRecord","readArtifactForLegacy","ai_analysis_artifact_chunk","ResultWriteManifest.values","resultWritesEnabled","b8EffectEnabled","b9ResultEnabled","controlled-writes-enabled"))
            assertFalse("只读列表路径不得出现 "+forbidden,block.contains(forbidden));
        assertTrue("只读列表必须复用 C1 统一可读态门",block.contains("assertReadable"));
    }

    // ---------- T10：仅 enabled（写开关全关）时列表可用、写回列表仍拒绝 ----------
    public void testT10OnlyMasterSwitchGatesTheList(){
        String run=completedReadRun();String id=chunked(run,12000);
        assertTrue("仅 enabled 时 12k chunked 必须可用",contains(items(),id));
        IllegalArgumentException blocked=reject(()->writes.resultArtifacts(book,1));
        assertTrue(blocked.getMessage().contains("AI_CAPABILITY_BLOCKED"));
    }

    // ---------- 排序与上限 ----------
    public void testNewestFirstAndCappedAtThirty(){
        String run=completedReadRun();List<String> ids=new ArrayList<>();
        for(int i=0;i<32;i++){String id=chunked(run,10);ids.add(id);f.db.update("update ai_analysis_artifact set created_at=date_sub(now(3),interval ? second) where artifact_id=?",i,id);}
        ArrayNode items=items();
        assertEquals(30,items.size());
        assertEquals(ids.get(0),items.get(0).path("selection").path("resultRef").asText());
        assertEquals(ids.get(29),items.get(29).path("selection").path("resultRef").asText());
    }
}
