package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.ruoyi.ai.domain.AiWorkbook;
import com.ruoyi.ai.mapper.AiWorkbookMapper;
import com.ruoyi.ai.mapper.WorkbookVersionMapper;
import com.ruoyi.ai.service.LlmClient;
import com.ruoyi.ai.service.LlmResponse;
import com.ruoyi.ai.util.ContentHashUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import static com.ruoyi.ai.agent.AgentJson.*;

/** Durable run scheduler with bounded model workers. Unknown browser calls are never replayed. */
@Service
@EnableScheduling
public class AgentRunService implements DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRunService.class);
    private static final String LEASE_LOST = "浏览器断线或租约过期；重新加载草稿后恢复，不能重放未知写入";
    private final AgentStore store;
    private final AgentWriteGuard guard;
    private final AgentTools tools;
    private final AiWorkbookMapper workbooks;
    private final WorkbookVersionMapper versions;
    private final LlmClient llm;
    private final TransactionTemplate tx;
    private final AgentPlanningDispatcher planning=new AgentPlanningDispatcher(2,8);
    @org.springframework.beans.factory.annotation.Autowired(required=false) private ControlledWriteService controlled;
    /** C2 hook: batched runs never plan or replay - the batch service settles them under the same locks. */
    @org.springframework.beans.factory.annotation.Autowired(required=false) private BatchWriteService batched;
    public boolean controlledWritesEnabled(){return controlled!=null&&controlled.enabled();}
    public boolean formatActionsEnabled(){return controlled!=null&&controlled.formatActionsEnabled();}
    public boolean filterActionsEnabled(){return controlled!=null&&controlled.filterActionsEnabled();}
    public boolean formulaActionsEnabled(){return controlled!=null&&controlled.formulaActionsEnabled();}
    public boolean mergeActionsEnabled(){return controlled!=null&&controlled.mergeActionsEnabled();}
    public boolean structureActionsEnabled(){return controlled!=null&&controlled.structureActionsEnabled();}
    public boolean sheetActionsEnabled(){return controlled!=null&&controlled.sheetActionsEnabled();}
    public boolean sheetDeleteActionsEnabled(){return controlled!=null&&controlled.sheetDeleteActionsEnabled();}
    public boolean sheetCopyActionsEnabled(){return controlled!=null&&controlled.sheetCopyActionsEnabled();}
    public boolean resultWritesEnabled(){return controlled!=null&&controlled.resultWritesEnabled();}
    public boolean resultSheetWritesEnabled(){return controlled!=null&&controlled.resultSheetWritesEnabled();}
    public boolean sheetRenameActionsEnabled(){return controlled!=null&&controlled.sheetRenameActionsEnabled();}
    public ObjectNode createControlled(ObjectNode request,long user){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.create(request,user);}
    public ArrayNode resultArtifacts(long workbook,long user){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.resultArtifacts(workbook,user);}
    /** C4-A read-only preview list: gated by the master switch only (decision A), independent of write capabilities. */
    public ObjectNode readOnlyResults(long workbook,long user){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.readOnlyResults(workbook,user);}
    public ObjectNode claimControlled(String id,long user,ObjectNode request){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.claim(id,user,request);}
    public ObjectNode receiptControlled(String id,long user,ObjectNode request){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.receipt(id,user,request,this::completeStep);}
    public ObjectNode uncertainControlled(String id,long user,ObjectNode request){require(controlled!=null,"CONTROLLED_DISABLED");return controlled.uncertain(id,user,request);}
    @Value("${ai.agent.b10-read-display-enabled:false}") private boolean readDisplay;
    public boolean readDisplayEnabled(){return enabled()&&readDisplay;}
    /** 独立只读查询开关（阶段 2A 决策二）：默认与主开关 ai.agent.enabled 一致，不复用受控写入开关。 */
    @Value("${ai.agent.query-enabled:${ai.agent.enabled:false}}") private boolean queryRowsEnabled;
    public boolean queryRowsEnabled(){return queryRowsEnabled;}
    @Value("${ai.agent.replanning-enabled:true}") private boolean replanning;
    @Value("${ai.agent.business-tools-enabled:true}") private boolean businessTools;
    @Value("${ai.agent.max-context-chars:24000}") private int contextLimit;
    @Value("${ai.agent.max-tokens:60000}") private int tokenLimit;
    @Value("${ai.agent.timeout-ms:900000}") private long timeoutMs;
    @Value("${ai.agent.complex-timeout-ms:${ai.agent.timeout-ms:1800000}}") private long complexTimeoutMs;
    public AgentRunService(AgentStore store, AgentWriteGuard guard, AgentTools tools, AiWorkbookMapper workbooks,
                           WorkbookVersionMapper versions, LlmClient llm, PlatformTransactionManager manager) {
        this.store=store;this.guard=guard;this.tools=tools;this.workbooks=workbooks;this.versions=versions;this.llm=llm;this.tx=new TransactionTemplate(manager);
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public boolean enabled(){return guard.enabled();}
    public boolean recoveryAvailable(){return guard.recoveryAvailable();}
    public ObjectNode workspace(long workbook,long user){return tx.execute(status->{
        AiWorkbook w=workbooks.selectByIdForUpdate(workbook,user);
        require(w!=null,workbookUnavailable(workbook,user,"workspace"));
        guard.lock(workbook,user);
        Map<String,Object> resolved=resolveBranchFallbackOnNullWithLineage(workbook,user,w,versionBranchLookup(),lineageLookup());
        require(resolved!=null,"分支不存在或无权访问");
        long branchId=branchId(resolved,workbook);
        Map<String,Object> branch=versions.selectBranchForUpdate(workbook,branchId,user);
        require(branch!=null,"分支不存在或无权访问");
        Map<String,Object> draft=versions.selectWorkingStateForUpdate(workbook,branchId,user);
        String content=draft==null?w.getContent():String.valueOf(draft.get("content"));
        require(draft==null||ContentHashUtils.sha256(content).equals(draft.get("contentHash")),"工作草稿完整性校验失败");
        JsonNode snapshot=parse(content);
        ObjectNode out=obj().put("workbookId",workbook).put("branchId",branchId).put("revision",hash(snapshot))
            .put("loadedRevision",ContentHashUtils.sha256(content)).put("draftVersion",draft==null?-1:((Number)draft.get("version")).longValue())
            .put("branchVersion",((Number)branch.get("version")).longValue()).put("workbookVersion",w.getVersion());
        out.set("headCommitId",JSON.valueToTree(branch.get("headCommitId")));out.put("branchName",String.valueOf(branch.get("branchName")));
        out.set("snapshot",snapshot);
        if(draft==null)out.putNull("workingState");
        else out.set("workingState",obj().put("version",((Number)draft.get("version")).longValue())
            .put("contentHash",String.valueOf(draft.get("contentHash")))
            .put("draftActionsJson",String.valueOf(draft.get("draftActionsJson")))
            .put("executedChangesJson",String.valueOf(draft.get("executedChangesJson"))));return out;
    });}
    /**
     * 阶段 2A：普通聊天的只读查询来源。只读、不加锁，读取与 {@link #current(long,long,long)} 同源的
     * 服务端草稿/工作簿快照，并返回 revision/loadedRevision 供回复声明来源。
     * 不做写能力检查（只读查询不受受控写入开关影响），但必须通过工作簿属主校验。
     *
     * 分支解析与 WorkbookVersionServiceImpl.status() 等价（2026-12-04 端到端缺陷修复）：
     * currentBranchId 非空先查该分支，为空或查不到时兜底 selectMainBranch；只读、不初始化、不写 currentBranchId。
     */
    public ObjectNode readOnlySnapshot(long workbook,long user){
        AiWorkbook w=workbooks.selectById(workbook,user);
        require(w!=null,workbookUnavailable(workbook,user,"readOnlySnapshot"));
        Map<String,Object> b=resolveReadOnlyBranchWithLineage(workbook,user,w.getCurrentBranchId(),w,versionBranchLookup(),lineageLookup());
        long branch=branchId(b,workbook);
        Map<String,Object> draft=versions.selectWorkingState(workbook,branch,user);
        String content=draft==null?w.getContent():String.valueOf(draft.get("content"));
        if(draft!=null)require(ContentHashUtils.sha256(content).equals(draft.get("contentHash")),"工作草稿完整性校验失败");
        JsonNode snapshot=parse(content);
        ObjectNode out=obj().put("workbookId",workbook).put("branchId",branch)
            .put("revision",hash(snapshot)).put("loadedRevision",ContentHashUtils.sha256(content))
            .put("draftVersion",draft==null?-1L:((Number)draft.get("version")).longValue());
        out.set("snapshot",snapshot);
        return out;
    }
    /**
     * P1-1：工作簿不存在与他人工作簿统一对外错误。状态码由 controller 的 409 映射统一；
     * 内部只记录"不可用"原因，不区分/不探测存在性，不向响应回显属主信息。
     */
    public static final String WORKBOOK_UNAVAILABLE="AI_WORKBOOK_UNAVAILABLE: 工作簿不存在或无权访问";
    private String workbookUnavailable(long workbook,long user,String operation){
        LOG.warn("[AgentRun] workbook unavailable operation={} workbookId={} userId={} reason={}",operation,workbook,user,"not-found-or-forbidden");
        return WORKBOOK_UNAVAILABLE;
    }
    /** 只读分支查找的最小抽象（与 BranchResolution.Lookup 同构，保留旧测试/调用签名）。 */
    interface ReadOnlyBranchLookup extends BranchResolution.Lookup {
    }
    /** 与 WorkbookVersionServiceImpl.status() 等价的解析：非空命中优先，为空或失效兜底 main（readOnlySnapshot 用）。 */
    static Map<String,Object> resolveReadOnlyBranch(long workbook,long user,Long currentBranchId,ReadOnlyBranchLookup lookup){
        return BranchResolution.resolveReadOnlyBranch(workbook,user,currentBranchId,lookup);
    }
    /** 仅 null 兜底 main；非空失效返回 null 交调用方按原契约拒绝（workspace/create/写路径用）。 */
    static Map<String,Object> resolveBranchFallbackOnNull(long workbook,long user,Long currentBranchId,ReadOnlyBranchLookup lookup){
        return BranchResolution.resolveBranchFallbackOnNull(workbook,user,currentBranchId,lookup);
    }
    /** Phase 1：仅 null fallback 硬校验血缘；非空 current 只审计、行为不变。 */
    static Map<String,Object> resolveBranchFallbackOnNullWithLineage(long workbook,long user,AiWorkbook wb,ReadOnlyBranchLookup lookup,BranchLineage.Lookup lineage){
        return BranchResolution.resolveBranchFallbackOnNullWithLineage(workbook,user,wb,lookup,lineage);
    }
    /** Phase 1：readOnlySnapshot 的 null fallback 硬校验；非空失效 fallback 只审计。 */
    static Map<String,Object> resolveReadOnlyBranchWithLineage(long workbook,long user,Long currentBranchId,AiWorkbook wb,ReadOnlyBranchLookup lookup,BranchLineage.Lookup lineage){
        return BranchResolution.resolveReadOnlyBranchWithLineage(workbook,user,currentBranchId,wb,lookup,lineage);
    }
    static long branchId(Map<String,Object> branch,long workbook){return BranchResolution.branchId(branch,workbook);}
    static boolean requestedBranchMatches(Map<String,Object> resolved,long requested,long workbook){return BranchResolution.requestedBranchMatches(resolved,requested,workbook);}
    /** 当前实例的分支查找适配（只读：selectBranch/selectMainBranch）。 */
    private ReadOnlyBranchLookup versionBranchLookup(){
        return new ReadOnlyBranchLookup(){
            public Map<String,Object> byId(long workbookId,long branchId,long userId){return versions.selectBranch(workbookId,branchId,userId);}
            public Map<String,Object> main(long workbookId,long userId){return versions.selectMainBranch(workbookId,userId);}
        };
    }
    private BranchLineage.Lookup lineageLookup(){
        return new BranchLineage.Lookup(){
            public Map<String,Object> commitById(String commitId){return versions.selectCommitById(commitId);}
            public Map<String,Object> initCommit(long workbookId,long branchId){return versions.selectInitCommit(workbookId,branchId);}
            public java.util.Date initCommitCreatedTime(long workbookId,long branchId){return versions.selectInitCommitCreatedTime(workbookId,branchId);}
            public Map<String,Object> snapshotByCommit(String commitId){return versions.selectSnapshotByCommitId(commitId);}
        };
    }
    private static final List<String> WRITE_AUTHORIZATION_FIELDS=Arrays.asList("writeScopes","expectedDraftVersion","expectedBranchVersion","loadedRevision");
    /** 请求是否携带任意写授权字段（用于区分写请求与只读请求）。 */
    public static boolean hasAnyWriteAuthorization(JsonNode request){for(String field:WRITE_AUTHORIZATION_FIELDS)if(request.has(field))return true;return false;}
    /** 写授权是否完整；不完整必须拒绝，不能把半套授权当只读请求放过。 */
    public static boolean hasCompleteWriteAuthorization(JsonNode request){for(String field:WRITE_AUTHORIZATION_FIELDS)if(!request.has(field))return false;return true;}
    public Set<String> availableTools(){Set<String> result=new TreeSet<>(AgentPlan.TOOLS);if(!readDisplayEnabled())result.remove("read_display");if(!queryRowsEnabled())result.removeAll(Arrays.asList("query_rows","extract_scalar","compute_scalar",ScalarTools.COUNT_DISTINCT_TOOL));if(!resultWritesEnabled())result.remove("write_result");if(!controlledWritesEnabled())result.remove("apply_actions");if(!businessTools)result.removeAll(Arrays.asList("build_dataset","aggregate_table","join_tables","derive_columns"));return result;}
    private void admitPlan(JsonNode plan,ObjectNode r){for(JsonNode step:plan.path("steps"))require(availableTools().contains(step.path("tool").asText()),"AI_CAPABILITY_BLOCKED: 当前不可用工具 "+step.path("tool").asText());ReadDisplayTools.checkRunContext(plan,r);AgentPlan.validateForRun(ResultPlan.admissionCopy(plan,resultWritesEnabled(),resultSheetWritesEnabled(),r),r.has("initialSnapshot")?r.path("initialSnapshot"):r.path("expectedSnapshot"),r.path("writeScopes"),r.path("activeSheetId").asText(),(r.path("allowOverwrite").asBoolean()||r.has("resultSheetAuthorization")),controlledWritesEnabled(),formatActionsEnabled(),filterActionsEnabled(),formulaActionsEnabled(),mergeActionsEnabled(),structureActionsEnabled(),sheetActionsEnabled(),sheetRenameActionsEnabled(),sheetCopyActionsEnabled(),sheetDeleteActionsEnabled(),r.path("scopeMode").asText(""));}
    private void enabledCheck(){require(enabled(),"Plan-and-Execute尚未启用，请先执行数据库迁移并配置ai.agent.enabled");}
    public ObjectNode get(String id,long user){ObjectNode r=store.get(id);require(r.path("userId").asLong()==user,"任务不存在或无权访问");return view(r);}
    /** Only server-recorded successful read_display outputs are exposed; never a client-selected artifact ID. */
    public ObjectNode readDisplayResults(String id,long user){
        ObjectNode r=store.get(id);require(r.path("userId").asLong()==user,"任务不存在或无权访问");guardOwnership(r.path("workbookId").asLong(),user);
        ArrayNode items=arr();for(JsonNode step:r.path("plan").path("steps"))if("read_display".equals(step.path("tool").asText())&&"SUCCEEDED".equals(step.path("status").asText())){
            JsonNode output=r.path("outputs").path(step.path("stepId").asText());require(output.path("resultRef").isTextual()&&output.path("sourceRevision").isTextual(),"READ_DISPLAY_INVALID: 只读步骤缺少来源");
            // Read an earlier successful step as historical data. Writeback still uses the unchanged current-revision guard.
            ObjectNode source=r.deepCopy();source.put("revision",text(output,"sourceRevision"));ObjectNode record=store.artifactRecord(source,text(output,"resultRef"));JsonNode data=record.path("data");
            require(ReadDisplayTools.TYPES.contains(data.path("type").asText())&&data.path("result").isObject(),"READ_DISPLAY_INVALID: 制品不是只读展示结果");
            ObjectNode item=(ObjectNode)data.deepCopy();item.put("stepId",step.path("stepId").asText()).put("objective",step.path("objective").asText()).put("sourceRevision",record.path("sourceRevision").asText());items.add(item);
        }
        return obj().put("runId",id).put("workbookId",r.path("workbookId").asLong()).set("items",items);
    }
    public List<JsonNode> events(String id,long user,long after){
        store.ownedWorkbook(id,user);
        List<JsonNode> out=new ArrayList<>();
        store.db.queryForList("select event_json from ai_agent_event where run_id=? and sequence_no>? order by sequence_no limit 200",
            String.class,id,Math.max(0,after)).forEach(s->out.add(parse(s)));
        return out;
    }
    public ObjectNode active(long workbook,long user){guardOwnership(workbook,user);if(!recoveryAvailable())return obj();List<String> ids=store.db.queryForList("select run_id from ai_agent_run where workbook_id=? and user_id=? order by created_at desc limit 1",String.class,workbook,user);return ids.isEmpty()?obj():get(ids.get(0),user);}
    /** Query persisted identity under the creation lock. Absence is never proof that creation failed. */
    public ObjectNode resolveCreation(ObjectNode query,long user){
        JsonNode request=query.path("request");require(request.isObject(),"WRITE_REQUEST_REQUIRED");String kind=text(query,"kind");require(Arrays.asList("PLAN_AGENT","CONTROLLED_WRITE").contains(kind),"WRITE_ENTRY_INVALID");
        long workbook=request.path("workbookId").asLong();String requestId=text(request,"requestId");require(requestId.length()<=80,"请求ID过长");
        return tx.execute(txStatus->{guard.lock(workbook,user);List<Map<String,Object>> rows=store.db.queryForList("select run_id,request_hash from ai_agent_run where user_id=? and request_id=?",user,requestId);
            if(rows.isEmpty())return obj().put("status","UNRESOLVED").put("requestId",requestId).put("creationVerified",false);
            ObjectNode r=store.locked(String.valueOf(rows.get(0).get("run_id")));boolean direct="CONTROLLED_WRITE".equals(r.path("kind").asText());
            String storedKind=r.path("kind").asText("PLAN_AGENT");
            require(kind.equals(storedKind)&&r.path("workbookId").asLong()==workbook&&r.path("branchId").asLong()==request.path("branchId").asLong(),"WRITE_IDEMPOTENCY_CONFLICT: 请求归属不一致");
            require((direct?WriteManifest.digest(request):hash(request)).equals(String.valueOf(rows.get(0).get("request_hash"))),"WRITE_IDEMPOTENCY_CONFLICT: 请求参数不一致");
            ObjectNode result=view(r);result.put("requestId",requestId);return obj().put("creationVerified",true).put("requestId",requestId).set("run",result);
        });
    }
    private void guardOwnership(long workbook,long user){require(workbooks.selectById(workbook,user)!=null,workbookUnavailable(workbook,user,"guardOwnership"));}
    private <T> T mutate(String id,long user,Function<ObjectNode,T> fn){
        return withLockedRun(id,user,r->{
            T out=fn.apply(r);
            store.save(r);
            return out;
        });
    }
    private <T> T withLockedRun(String id,long user,Function<ObjectNode,T> fn){
        long workbook=store.ownedWorkbook(id,user);
        return tx.execute(status->{
            guard.lock(workbook,user);
            ObjectNode r=store.locked(id);
            require(r.path("userId").asLong()==user&&r.path("workbookId").asLong()==workbook,"任务不存在或无权访问");
            return fn.apply(r);
        });
    }
    public ObjectNode create(ObjectNode req,long user){WriteManifest.checkTransport(req);enabledCheck();
        String goal=text(req,"goal"),requestId=text(req,"requestId");require(goal.length()<=8000&&requestId.length()<=80,"请求过长");long workbook=req.path("workbookId").asLong(),branch=req.path("branchId").asLong();
        return tx.execute(status->{
            // P1-1：不存在与他人工作簿统一为同一条对外错误；不区分、不探测存在性。
            AiWorkbook w=workbooks.selectById(workbook,user);require(w!=null,workbookUnavailable(workbook,user,"create"));
            guard.lock(workbook,user);
            List<String> previous=store.db.queryForList("select run_id from ai_agent_run where user_id=? and request_id=?",String.class,user,requestId);
            if(!previous.isEmpty()){ObjectNode old=store.get(previous.get(0));require(old.path("requestHash").asText().equals(hash(req)),"相同requestId参数不一致");return view(old);}
            Map<String,Object> resolved=resolveBranchFallbackOnNullWithLineage(workbook,user,w,versionBranchLookup(),lineageLookup());
            require(requestedBranchMatches(resolved,branch,workbook),"工作簿分支已变化");
            Map<String,Object> b=versions.selectBranch(workbook,branch,user);require(b!=null,"分支不存在");
            JsonNode snapshot=current(workbook,branch,user);String revision=hash(snapshot);require(revision.equals(text(req,"expectedRevision")),"工作草稿已变化，请重新打开后再运行");
            if(req.hasNonNull("conversationId"))require(!store.db.queryForList("select conversation_id from ai_conversation where conversation_id=? and user_id=? and workbook_id=?",req.path("conversationId").asText(),user,workbook).isEmpty(),"会话与工作簿不匹配");
            store.db.update("insert ignore into ai_agent_lease(workbook_id) values (?)",workbook);
            String id=UUID.randomUUID().toString();long now=System.currentTimeMillis();
            require(store.db.update("update ai_agent_lease set run_id=?,fencing_token=fencing_token+1,expires_at=? where workbook_id=? and run_id is null",id,now+120000,workbook)==1,"已有活动任务，不能重复创建");
            long fence=store.db.queryForObject("select fencing_token from ai_agent_lease where workbook_id=?",Long.class,workbook);
            ObjectNode r=obj().put("runId",id).put("userId",user).put("workbookId",workbook).put("branchId",branch).put("requestHash",hash(req))
                .put("goal",goal).put("requestId",requestId).put("entryPoint","plan-agent").put("status","QUEUED").put("version",0).put("eventSeq",0).put("revision",revision).put("startRevision",revision)
                .put("fencingToken",fence).put("startedAt",now).put("deadline",now+timeoutMs).put("modelCalls",0).put("tokens",0).put("replans",0).put("planVersion",0)
                .put("allowOverwrite",req.path("allowOverwrite").asBoolean()).put("persistenceStatus","SAVED");
            r.set("outputs",obj());r.set("completedSteps",arr());r.set("constraints",arr());r.set("initialSnapshot",snapshot);r.set("expectedSnapshot",snapshot);
            if(controlledWritesEnabled()){
                // 阶段 2A 决策二：只读计划不再强制写授权。请求未携带任何写授权字段时按只读请求创建；
                // 一旦计划中出现写工具，admitPlan 会经 WriteManifest.checkScopes/sameVersion 立即拒绝。
                // 半套写授权（例如只有 writeScopes 没有版本）仍按原契约拒绝。
                require(!hasAnyWriteAuthorization(req)||hasCompleteWriteAuthorization(req),"WRITE_VERSION_REQUIRED: 写授权字段不完整");
                if(hasCompleteWriteAuthorization(req)){
                    String scopeMode=req.path("scopeMode").asText("");
                    if("workbook".equals(scopeMode))WriteManifest.checkWorkbookScopes(req.path("writeScopes"),snapshot);else WriteManifest.checkScopes(req.path("writeScopes"),snapshot);
                    Map<String,Object> draft=versions.selectWorkingStateForUpdate(workbook,branch,user);String content=draft==null?w.getContent():String.valueOf(draft.get("content"));
                    require(req.path("expectedDraftVersion").asLong()==(draft==null?-1:((Number)draft.get("version")).longValue())&&req.path("expectedBranchVersion").asLong()==((Number)b.get("version")).longValue()&&req.path("loadedRevision").asText().equals(ContentHashUtils.sha256(content)),"WRITE_VERSION_CONFLICT");
                    r.set("writeScopes",req.path("writeScopes"));r.put("scopeMode",scopeMode);r.set("expectedDraftVersion",req.path("expectedDraftVersion"));r.set("expectedBranchVersion",req.path("expectedBranchVersion"));r.set("loadedRevision",req.path("loadedRevision"));r.put("activeSheetId",text(req,"activeSheetId"));
                }
            }
            if(req.has("readSelection"))r.set("readSelection",ReadDisplayTools.selection(req.path("readSelection"),snapshot,r.path("activeSheetId").asText()));
            if(req.has("resultSheetAuthorization")){r.set("resultSheetAuthorization",req.path("resultSheetAuthorization").deepCopy());controlled.authorizeResultSheet(r,snapshot);}
            store.db.update("insert into ai_agent_run(run_id,user_id,workbook_id,branch_id,request_id,request_hash,status,state_json,row_version,updated_at,created_at) values (?,?,?,?,?,?,?, ?,0,now(3),now(3))",id,user,workbook,branch,requestId,hash(req),"QUEUED",r.toString());
            store.event(r,"CREATED","已取得工作区写租约，开始读取结构与制定计划");store.save(r);return view(r);
        });
    }
    private JsonNode current(long workbook,long branch,long user){Map<String,Object> draft=versions.selectWorkingState(workbook,branch,user);return parse(draft==null?workbooks.selectById(workbook,user).getContent():String.valueOf(draft.get("content")));}
    private void lease(ObjectNode r){long now=System.currentTimeMillis();require(!store.db.queryForList("select workbook_id from ai_agent_lease where workbook_id=? and run_id=? and fencing_token=? and expires_at>?",r.path("workbookId").asLong(),r.path("runId").asText(),r.path("fencingToken").asLong(),now).isEmpty(),"租约已过期，请核实后恢复");}
    private void sameRevision(ObjectNode r){require(hash(current(r.path("workbookId").asLong(),r.path("branchId").asLong(),r.path("userId").asLong())).equals(r.path("revision").asText()),"工作草稿版本冲突");}
    public ObjectNode heartbeat(String id, long user, ObjectNode req) {
        long fence = req.path("fencingToken").asLong();
        if (req.path("lightweight").isBoolean() && req.path("lightweight").asBoolean()) {
            require(WriteManifest.sameIntegral(req.path("fencingToken"), fence), "陈旧租约");
            return tx.execute(status -> {
                // Plain consistent reads do not compete with the workbook/run locks held during a write.
                List<Long> workbooks = store.db.queryForList(
                    "select r.workbook_id from ai_agent_run r join ai_workbook w "
                    + "on w.workbook_id=r.workbook_id and w.user_id=r.user_id "
                    + "where r.run_id=? and r.user_id=? and r.status in "
                    + "('QUEUED','PREPARING','PLANNING','EXECUTING','REPLANNING','VERIFYING','WAITING_USER')",
                    Long.class, id, user);
                require(workbooks.size() == 1, "任务不存在、已停止或无权访问");
                long workbook = workbooks.get(0);
                // Acquire only the lease row and sample time after any lock wait. Never revive an expired lease.
                List<Long> leases = store.db.queryForList(
                    "select expires_at from ai_agent_lease where workbook_id=? and run_id=? and fencing_token=? for update",
                    Long.class, workbook, id, fence);
                long now = System.currentTimeMillis();
                require(leases.size() == 1 && leases.get(0) > now, "租约已过期，请核实后恢复");
                long expiry = Math.max(leases.get(0), now + 120000);
                if (expiry > leases.get(0)) {
                    require(store.db.update("update ai_agent_lease set expires_at=? where workbook_id=? "
                        + "and run_id=? and fencing_token=? and expires_at>?", expiry, workbook, id, fence, now) == 1,
                        "租约已变化，请核实后恢复");
                }
                return obj().put("runId", id).put("fencingToken", fence).put("expiresAt", expiry);
            });
        }
        return mutate(id, user, r -> {
            require(fence == r.path("fencingToken").asLong(), "陈旧租约");
            lease(r);
            store.db.update("update ai_agent_lease set expires_at=? where workbook_id=? and run_id=?",
                System.currentTimeMillis() + 120000, r.path("workbookId").asLong(), id);
            return view(r);
        });
    }
    public ObjectNode claim(String id,long user,ObjectNode req){
        require(false,"SNAPSHOT_WRITE_BLOCKED: A1 已阻断完整 Snapshot 智能体写入，请核实或取消旧任务");
        return mutate(id,user,r->{lease(r);sameRevision(r);if(!"EXECUTING".equals(r.path("status").asText())||!r.has("call"))return obj();ObjectNode c=(ObjectNode)r.get("call");
        if(!"PENDING".equals(c.path("status").asText()))return obj();require(req.path("fencingToken").asLong()==r.path("fencingToken").asLong(),"陈旧租约");
        c.put("status","CLAIMED").put("claimToken",UUID.randomUUID().toString()).put("claimedAt",System.currentTimeMillis()).put("clientId",text(req,"clientId"));store.call(r,c);store.event(r,"CALL_CLAIMED","浏览器已领取写入，等待回读和保存证据");
        ObjectNode result=c.deepCopy();result.set("snapshot",r.path("proposal"));result.put("revisionBefore",r.path("revision").asText());result.put("fencingToken",r.path("fencingToken").asLong());return result;
    });}
    public ObjectNode receipt(String id,long user,ObjectNode req){return mutate(id,user,r->{
        String callId=text(req,"callId");List<String> prior=store.db.queryForList("select call_json from ai_agent_tool_call where run_id=? and call_id=?",String.class,id,callId);require(!prior.isEmpty(),"调用不存在");JsonNode recorded=parse(prior.get(0));
        require(recorded.path("claimToken").asText().equals(text(req,"claimToken"))&&recorded.path("argsHash").asText().equals(text(req,"argsHash")),"领取令牌或参数摘要不一致");
        if("SUCCEEDED".equals(recorded.path("status").asText())){require(recorded.path("receiptHash").asText().equals(hash(req)),"重复回执内容不一致");return view(r);}
        require(!req.path("ok").asBoolean(),"SNAPSHOT_WRITE_BLOCKED: 未持久化的完整 Snapshot 回执已拒绝");
        lease(r);sameRevision(r);require(req.path("fencingToken").asLong()==r.path("fencingToken").asLong(),"陈旧写入已拒绝");
        ObjectNode c=(ObjectNode)r.path("call");require(c.path("callId").asText().equals(callId)&&"CLAIMED".equals(c.path("status").asText()),"调用状态不允许回执");
        if(!req.path("ok").asBoolean()){c.put("status","UNKNOWN");store.call(r,c);pause(r,"浏览器执行失败或回滚尚未核实，请重新加载服务器草稿后恢复");return view(r);}
        JsonNode actual=req.path("snapshot"),expected=r.path("proposal");require(actual.isObject()&&actual.toString().length()<=20000000,"浏览器快照无效或过大");
        require(sameContent(actual,expected),"回读结果与受控写入计划不符，未保存");
        require(req.path("calculationVerified").asBoolean(),"公式计算尚未完成，未保存");
        persist(r,actual,c);c.put("status","SUCCEEDED").put("receiptHash",hash(req)).put("persistenceStatus","SAVED").put("revisionAfter",r.path("revision").asText());store.call(r,c);
        ObjectNode output=obj().put("callId",callId).put("validation","PASSED").put("persistenceStatus","SAVED").put("sourceRevision",r.path("revision").asText());completeStep(r,output);r.remove(Arrays.asList("call","proposal"));
        if(r.path("cancelRequested").asBoolean())finish(r,"CANCELLED","在途步骤已核实保存，任务已停止");return view(r);
    });}
    private static JsonNode canonical(JsonNode snapshot){ObjectNode out=obj();Iterator<Map.Entry<String,JsonNode>> sheets=snapshot.path("sheets").fields();while(sheets.hasNext()){Map.Entry<String,JsonNode> entry=sheets.next();JsonNode s=entry.getValue();ObjectNode ss=obj().put("name",s.path("name").asText());ObjectNode cells=obj();Iterator<Map.Entry<String,JsonNode>> rows=s.path("cellData").fields();while(rows.hasNext()){Map.Entry<String,JsonNode> row=rows.next();Iterator<Map.Entry<String,JsonNode>> cs=row.getValue().fields();while(cs.hasNext()){Map.Entry<String,JsonNode> ce=cs.next();JsonNode v=ce.getValue();ObjectNode cv=obj();for(String f:Arrays.asList("v","f","s","p"))if(v.hasNonNull(f)){JsonNode val=v.get(f);if("s".equals(f)&&val.isTextual())val=snapshot.path("styles").path(val.asText());if("v".equals(f)&&v.hasNonNull("f"))continue;if(val.isNumber())val=DecimalNode.valueOf(val.decimalValue().stripTrailingZeros());cv.set(f,val);}if(cv.size()>0)cells.set(row.getKey()+":"+ce.getKey(),cv);}}
        ss.set("cells",cells);ss.set("merges",s.path("mergeData").isMissingNode()?arr():s.path("mergeData"));
        for(String key:Arrays.asList("rowCount","columnCount","rowData","columnData"))ss.set(key,s.path(key).isMissingNode()?obj():s.path(key));out.set(entry.getKey(),ss);}return out;}
    public static boolean sameContent(JsonNode a,JsonNode b){return canonical(a).equals(canonical(b));}
    private void persist(ObjectNode r,JsonNode snapshot,ObjectNode c){long w=r.path("workbookId").asLong(),b=r.path("branchId").asLong(),u=r.path("userId").asLong();Map<String,Object> branch=versions.selectBranch(w,b,u);Map<String,Object> prior=versions.selectWorkingState(w,b,u);
        ArrayNode changes=prior==null?arr():(ArrayNode)parse(String.valueOf(prior.get("executedChangesJson")));ArrayNode actions=prior==null?arr():(ArrayNode)parse(String.valueOf(prior.get("draftActionsJson")));
        ObjectNode change=obj().put("schemaVersion","1.0").put("source","ai").put("kind","agent-step").put("operationId",c.path("callId").asText()).put("runId",r.path("runId").asText()).put("beforeHash",r.path("revision").asText()).put("afterHash",hash(snapshot)).put("needsSnapshotDiff",true);change.set("inputBindings",c.path("args"));changes.add(change);actions.add(c.path("args"));
        Map<String,Object> state=new HashMap<>();state.put("workbookId",w);state.put("branchId",b);state.put("ownerUserId",u);state.put("baseCommitId",branch.get("headCommitId"));state.put("draftActionsJson",actions.toString());state.put("executedChangesJson",changes.toString());state.put("content",snapshot.toString().getBytes(StandardCharsets.UTF_8));state.put("contentHash",ContentHashUtils.sha256(snapshot.toString()));versions.upsertWorkingState(state);
        r.put("revision",hash(snapshot));r.set("expectedSnapshot",snapshot);r.put("persistenceStatus","SAVED");store.event(r,"SAVED","步骤已回读核对并保存工作草稿，未创建正式Commit");
    }
    private boolean canReviewGroupedWrite(ObjectNode run) {
        return enabled() && businessTools && resultWritesEnabled() && "plan-agent".equals(run.path("entryPoint").asText())
            && !run.path("cancelRequested").asBoolean() && !run.has("call") && !run.has("plan")
            && !run.has("lastControlledResult") && !run.has("unresolvedLegacyCall")
            && run.path("planVersion").asInt() == 0 && run.path("completedSteps").size() == 0
            && (run.has("overwriteRequest") || legacyOverwritePause(run));
    }

    private boolean legacyOverwritePause(ObjectNode run) {
        return "PAUSED".equals(run.path("status").asText())
            && (leaseLossRecorded(run) || run.path("message").asText().contains("WRITE_POLICY_DENIED: 目标已有内容"));
    }

    private ObjectNode reviewGroupedWrite(ObjectNode run, ObjectNode candidate) {
        ObjectNode request = GroupedQuantityPlan.overwriteRequest(run, candidate);
        if (request == null) return null;
        ObjectNode preview = obj().setAll(run);
        preview.put("allowOverwrite", true);
        admitPlan(candidate, preview);
        return request;
    }

    public ObjectNode confirmOverwrite(String id, long user, ObjectNode req) {
        return mutate(id, user, run -> {
            require(Arrays.asList("WAITING_USER", "PAUSED").contains(run.path("status").asText())
                && canReviewGroupedWrite(run), "当前任务没有待确认的覆盖请求");
            ObjectNode plan = GroupedQuantityPlan.tryBuild(run);
            require(plan != null, "覆盖计划已变化，请重新发起任务");
            ObjectNode request = reviewGroupedWrite(run, plan);
            require(request != null && req.path("token").isTextual() && req.path("token").equals(request.path("token"))
                && (!run.has("overwriteRequest") || request.equals(run.get("overwriteRequest"))),
                "覆盖请求已失效，请重新核实目标区域");
            require(!blockUnsafeReplan(run), "存在未核实或已完成的写入，不能再次执行");
            long workbook = run.path("workbookId").asLong();
            ObjectNode current = workspace(workbook, user);
            require(run.path("branchId").asLong() == current.path("branchId").asLong()
                && WriteManifest.sameIntegral(run.path("expectedBranchVersion"), current.path("branchVersion").asLong())
                && WriteManifest.sameIntegral(run.path("expectedDraftVersion"), current.path("draftVersion").asLong())
                && run.path("loadedRevision").equals(current.path("loadedRevision"))
                && run.path("revision").equals(current.path("revision"))
                && run.path("revision").asText().equals(hash(run.path("expectedSnapshot"))),
                "WRITE_VERSION_CONFLICT: 工作簿或草稿已变化，请重新核实");
            long fence = run.path("fencingToken").asLong();
            long now = System.currentTimeMillis();
            require(fence < Long.MAX_VALUE && store.db.update(
                "update ai_agent_lease set fencing_token=?,expires_at=? where workbook_id=? and run_id=? and fencing_token=?",
                fence + 1, now + 120000, workbook, id, fence) == 1, "任务租约已变化，不能继续覆盖");
            run.put("fencingToken", fence + 1).put("deadline", now + timeoutMs);
            run.remove(Arrays.asList("overwriteRequest", "question", "message"));
            run.put("allowOverwrite", true).put("groupedOverwriteApproved", true);
            store.event(run, "OVERWRITE_CONFIRMED", "已同意本次覆盖 " + request.path("sheetName").asText()
                + "!" + request.path("range").asText());
            acceptPlan(run, plan);
            require("EXECUTING".equals(run.path("status").asText()), "覆盖计划校验失败");
            return view(run);
        });
    }

    public ObjectNode cancel(String id,long user){return mutate(id,user,r->{if(terminal(r))return view(r);r.put("status","CANCELLING").put("cancelRequested",true);
        if (r.has("overwriteRequest")) r.remove(Arrays.asList("overwriteRequest", "question"));
        // C2-review P1②: a batched run never bypasses the batch ledger on cancel - in-flight batches are
        // isolated (UNKNOWN+fencing bump) first and the cancellation finalizes only after server-verified
        // settlement (reconcile); the lease protection stays held until then.
        if(BatchWriteService.ownsBatchedLifecycle(r)){require(batched!=null,"AI_CAPABILITY_BLOCKED: 批次服务未启用，无法安全取消批次任务");batched.cancelRunLocked(r);return view(r);}
        if(controlled!=null&&controlled.reconcileLifecycleLocked(r))return view(r);JsonNode c=r.path("call");if(Arrays.asList("CLAIMED","UNKNOWN").contains(c.path("status").asText())){store.event(r,"CANCELLING","等待在途写入核实；请重新加载服务器草稿后确认停止");}else{if(c.path("transportVersion").asInt()==2&&"PENDING".equals(c.path("status").asText())){((ObjectNode)c).put("status","CANCELLED");store.call(r,(ObjectNode)c);}finish(r,"CANCELLED","任务已停止，已保存的步骤仍然保留");}return view(r);});}
    public ObjectNode resume(String id,long user,ObjectNode req){return mutate(id,user,r->{require(Arrays.asList("PAUSED","CANCELLING","WAITING_USER").contains(r.path("status").asText()),"当前状态不能恢复");
        JsonNode trusted=current(r.path("workbookId").asLong(),r.path("branchId").asLong(),user);
        require(req.path("reloadedServerDraft").asBoolean()&&hash(trusted).equals(text(req,"expectedRevision")),"必须先重新加载服务器草稿，核实在途结果");
        require(!r.has("call")||r.path("cancelRequested").asBoolean(),"SNAPSHOT_WRITE_BLOCKED: 旧写任务仅允许核实后安全取消，不能重放");
        List<Long> fences=store.db.queryForList("select fencing_token from ai_agent_lease where workbook_id=? and run_id=? for update",Long.class,r.path("workbookId").asLong(),id);require(fences.size()==1,"任务租约已丢失");
        long priorFence=fences.get(0),highest=Math.max(priorFence,r.path("fencingToken").asLong());require(highest<Long.MAX_VALUE,"RESULT_UNKNOWN: fencing token 已耗尽");long fence=highest+1;
        require(store.db.update("update ai_agent_lease set fencing_token=?,expires_at=? where workbook_id=? and run_id=? and fencing_token=?",fence,System.currentTimeMillis()+120000,r.path("workbookId").asLong(),id,priorFence)==1,"任务租约已变化");r.put("fencingToken",fence);
        if(r.has("call")){
            List<String> calls=store.db.queryForList("select call_json from ai_agent_tool_call where run_id=? and call_id=? for update",String.class,id,text(r.path("call"),"callId"));
            if(calls.isEmpty()){
                require(!WriteManifest.isControlledTransport(r.path("call").path("transportVersion"))&&!"CONTROLLED_WRITE".equals(r.path("kind").asText()),"RESULT_UNKNOWN: 受控调用账本缺失，保持保护");
                // Historical A1 tasks may predate the call ledger. Preserve their unknown facts;
                // only stop after trusted draft reload and fencing, never fabricate a success or replay.
                r.set("unresolvedLegacyCall",r.path("call").deepCopy());r.put("legacyCallResolution","server-draft-reloaded-and-fenced; ledger absent");
            }else{require(calls.size()==1,"RESULT_UNKNOWN: 调用账本不唯一，保持保护");ObjectNode c=(ObjectNode)parse(calls.get(0));
            // The persisted ledger wins over stale run.call. Never rewrite a saved receipt as cancelled.
            if("SUCCEEDED".equals(c.path("status").asText())){
                if(WriteManifest.isControlledTransport(c.path("transportVersion"))){require(ControlledWriteService.hasSavedReceiptEvidence(c),"RESULT_UNKNOWN: 成功调用缺少完整保存证据");r.set("lastControlledResult",c.path("result"));r.set("lastControlledManifest",c.path("manifest"));}
                r.put("persistenceStatus","SAVED");
            }else{require(Arrays.asList("PENDING","CLAIMED","UNKNOWN","CANCELLED").contains(c.path("status").asText()),"RESULT_UNKNOWN: 调用状态不能安全取消");c.put("status","CANCELLED").put("resolution","server-draft-reloaded");store.call(r,c);}}
            r.remove(Arrays.asList("call","proposal"));
        }
        if(r.path("cancelRequested").asBoolean()){
            // C2-review P1②: resume must not finalize a batched cancellation either - the batch ledger
            // isolates in-flight batches and only server-verified settlement (reconcile) may finalize.
            if(BatchWriteService.ownsBatchedLifecycle(r)){require(batched!=null,"RESULT_UNKNOWN: 批次服务未启用，取消需经服务端核实");batched.cancelRunLocked(r);return view(r);}
            finish(r,"CANCELLED","在途调用已隔离，保留已保存步骤并停止");return view(r);}
        r.put("status","PAUSED");store.event(r,"RECONCILED","已核对服务器草稿并更新fencing token；A1 不重放旧任务，可安全取消");return view(r);
    });}
    public ObjectNode answer(String id,long user,ObjectNode req){return mutate(id,user,r->{
        require(!r.has("overwriteRequest") && !r.path("groupedOverwriteApproved").asBoolean(),
            "本次覆盖仅限已展示的区域，请确认或停止任务");
        require(Arrays.asList("WAITING_USER","PAUSED","EXECUTING").contains(r.path("status").asText()),"当前状态不能追加条件");String answer=text(req,"answer");require(answer.length()<=4000,"补充条件过长");((ArrayNode)r.path("constraints")).add(answer);if(blockUnsafeReplan(r))return view(r);r.put("status",r.has("plan")?"REPLANNING":"QUEUED");r.remove("question");store.event(r,"USER_ANSWER","已保存用户补充条件，等待修订未完成步骤");return view(r);});}
    /** A2 has no proof of safe compensation/effect reuse: retain facts and pause every historical write replan. */
    private boolean blockUnsafeReplan(ObjectNode r) {
        String reason=null;
        if (r.path("groupedOverwriteApproved").asBoolean()) reason="REPLAN_UNSAFE: 覆盖确认仅限原计划";
        if(r.has("call"))reason="RESULT_UNKNOWN: 存在未核实调用，禁止重规划与重放";
        for(JsonNode step:r.path("completedSteps"))if(AgentPlan.WRITES.contains(step.path("tool").asText())||step.path("tool").asText().isEmpty())reason="REPLAN_UNSAFE: 已完成写步骤，尚不能证明重规划安全";
        for(JsonNode step:r.path("plan").path("steps"))if("SUCCEEDED".equals(step.path("status").asText())&&AgentPlan.WRITES.contains(step.path("tool").asText()))reason="REPLAN_UNSAFE: 当前计划包含已完成写入";
        for(Map<String,Object> row:store.db.queryForList("select status,call_json from ai_agent_tool_call where run_id=?",r.path("runId").asText())){
            String status=String.valueOf(row.get("status"));
            if(Arrays.asList("PENDING","CLAIMED","UNKNOWN").contains(status))reason="RESULT_UNKNOWN: 调用账本存在未完成结果，禁止自动重放";
            if("SUCCEEDED".equals(status)){JsonNode call=parse(String.valueOf(row.get("call_json")));if(AgentPlan.WRITES.contains(call.path("tool").asText())||!AgentPlan.TOOLS.contains(call.path("tool").asText()))reason="REPLAN_UNSAFE: 调用账本已有写入事实";}
        }
        for(String definition:store.db.queryForList("select definition_json from ai_agent_step where run_id=? and status='SUCCEEDED'",String.class,r.path("runId").asText())){
            JsonNode step=parse(definition);if(AgentPlan.WRITES.contains(step.path("tool").asText())||!AgentPlan.TOOLS.contains(step.path("tool").asText()))reason="REPLAN_UNSAFE: 步骤账本已有写入事实";
        }
        if(reason==null)return false;pause(r,reason+"；保留现有计划、输出和已保存内容，请核实或取消");return true;
    }
    private static boolean terminal(JsonNode r){return Arrays.asList("COMPLETED","CANCELLED","FAILED").contains(r.path("status").asText());}
    private void pause(ObjectNode r,String why){r.put("status","PAUSED").put("message",why);store.event(r,"PAUSED",why);}
    private void finish(ObjectNode r,String status,String why){r.put("status",status).put("message",why);store.db.update("update ai_agent_lease set run_id=null,expires_at=0 where workbook_id=? and run_id=?",r.path("workbookId").asLong(),r.path("runId").asText());store.event(r,status,why);}
    private ObjectNode view(ObjectNode r){
        ObjectNode visible=obj().setAll(r);
        visible.remove(Arrays.asList("initialSnapshot","expectedSnapshot","proposal","requestHash","batchPlan","batchPlanId","batchPlanSheetIndex"));
        ObjectNode v=visible.deepCopy();
        // Older paused runs have no saved prompt. Reconstruct it without mutating state on GET.
        if (!r.has("overwriteRequest") && legacyOverwritePause(r) && canReviewGroupedWrite(r)) {
            try {
                ObjectNode candidate = GroupedQuantityPlan.tryBuild(r);
                ObjectNode request = candidate == null ? null : reviewGroupedWrite(r, candidate);
                if (request != null) v.set("overwriteRequest", request);
            } catch (IllegalArgumentException invalid) {
                // Retain the original paused state and cancellation controls if validation fails.
                LOG.debug("Grouped overwrite preview unavailable for run {}", r.path("runId").asText());
            }
        }
        if(v.has("call"))((ObjectNode)v.get("call")).remove("claimToken");
        if(v.path("unresolvedLegacyCall").isObject())((ObjectNode)v.get("unresolvedLegacyCall")).remove("claimToken");
        return v;
    }
    private String scanAfterRunId="";
    @Scheduled(fixedDelay=1500)
    public void tick(){
        try{
            if(!recoveryAvailable())return;
            List<Map<String,Object>> runs=store.db.queryForList(
                "select run_id,user_id,case when status='PAUSED' and JSON_VALID(state_json) then "
                    +"cast(JSON_EXTRACT(state_json,'$.message','$.call.status','$.call.transportVersion','$.kind') "
                    +"as char character set utf8mb4) end as pause_state "
                    +"from ai_agent_run where run_id>? and status in ('QUEUED','PREPARING','PLANNING','EXECUTING','REPLANNING',"
                    +"'VERIFYING','CANCELLING','PAUSED','WAITING_USER') order by run_id limit 20",scanAfterRunId);
            if(runs.isEmpty()){scanAfterRunId="";return;}
            for(Map<String,Object> row:runs){
                String id=String.valueOf(row.get("run_id"));
                scanAfterRunId=id;
                long user=((Number)row.get("user_id")).longValue();
                try{
                    if(!alreadyPausedWithoutCall(row.get("pause_state")))scheduleRun(id,user);
                }catch(Exception e){
                    LOG.warn("Agent run {} paused: {}",id,e.getMessage());
                    try{mutate(id,user,r->{if(!terminal(r))pause(r,e.getMessage());return null;});}
                    catch(Exception ignored){LOG.warn("Agent state unavailable: {}",id);}
                }
            }
        }catch(Exception e){LOG.warn("Agent scheduler unavailable; check migration: {}",e.getMessage());}
    }
    void scheduleRun(String id,long user){
        ObjectNode job=withLockedRun(id,user,this::advanceScheduled);
        if(job!=null&&!planning.submit(()->{
            try{plan(job,user);}
            catch(Exception failure){LOG.warn("Agent planning {} failed after dispatch: {}",id,failure.getMessage());}
        })){
            mutate(id,user,r->{
                if("PLANNING".equals(r.path("status").asText())&&r.path("planningToken").equals(job.path("planningToken")))
                    pause(r,"模型工作队列已满；本次调用未执行，请核实后恢复");
                return null;
            });
        }
    }
    @Override public void destroy(){planning.close();}
    static boolean alreadyPausedWithoutCall(Object projection){
        if(!(projection instanceof String))return false;
        JsonNode fields=parse((String)projection);
        // Missing paths are omitted. A single element also excludes controlled and batched runs with an explicit kind.
        return fields.isArray()&&fields.size()==1&&LEASE_LOST.equals(fields.get(0).asText());
    }
    private static boolean leaseLossRecorded(JsonNode r){
        return "PAUSED".equals(r.path("status").asText())&&LEASE_LOST.equals(r.path("message").asText());
    }
    private ObjectNode advanceScheduled(ObjectNode r){
        boolean managed=BatchWriteService.ownsBatchedLifecycle(r)||ControlledWriteService.ownsLifecycle(r);
        String status=r.path("status").asText();
        boolean mayBeIdle="PLANNING".equals(status)||leaseLossRecorded(r);
        long eventSeq=r.path("eventSeq").asLong();
        ObjectNode job=advance(r);
        if(managed||!mayBeIdle||!status.equals(r.path("status").asText())||eventSeq!=r.path("eventSeq").asLong())store.save(r);
        return job;
    }
    private ObjectNode advance(ObjectNode r){if(terminal(r))return null;
        if(batched!=null&&BatchWriteService.ownsBatchedLifecycle(r)){batched.reconcileRunLocked(r);return null;}
        if(controlled!=null&&controlled.reconcileLifecycleLocked(r))return null;
        try{lease(r);}catch(Exception e){
            boolean claimed="CLAIMED".equals(r.path("call").path("status").asText());
            if(claimed){((ObjectNode)r.get("call")).put("status","UNKNOWN");store.call(r,(ObjectNode)r.get("call"));}
            if(claimed||!leaseLossRecorded(r))pause(r,LEASE_LOST);
            return null;
        }
        if(System.currentTimeMillis()>=r.path("deadline").asLong()){if(!"PAUSED".equals(r.path("status").asText()))pause(r,"任务时间预算已耗尽；请核实或取消，不自动重放");return null;}
        if(Arrays.asList("QUEUED","REPLANNING").contains(r.path("status").asText())&&blockUnsafeReplan(r))return null;
        if(!enabled()||Arrays.asList("PAUSED","WAITING_USER").contains(r.path("status").asText()))return null;
        sameRevision(r);
        String status=r.path("status").asText();
        if("CANCELLING".equals(status))return null;
        if("PLANNING".equals(status)){if(System.currentTimeMillis()-r.path("planningAt").asLong()>90000)pause(r,"模型调用中断，请恢复任务");return null;}
        if("QUEUED".equals(status)||"REPLANNING".equals(status)){
            if(blockUnsafeReplan(r))return null;
            if ("QUEUED".equals(status) && businessTools && resultWritesEnabled()) {
                ObjectNode grouped;
                try {
                    grouped = GroupedQuantityPlan.tryBuild(r);
                    if (grouped != null) {
                        ObjectNode request = reviewGroupedWrite(r, grouped);
                        if (request != null) {
                            r.set("overwriteRequest", request);
                            r.put("allowOverwrite", false).put("status", "WAITING_USER")
                                .put("question", "目标区域已有内容，是否同意本次覆盖？");
                            store.event(r, "WAITING_USER", r.path("question").asText());
                            return null;
                        }
                    }
                } catch (IllegalArgumentException invalid) {
                    pause(r, "分组汇总无法执行：" + invalid.getMessage());
                    return null;
                }
                if (grouped != null) {
                    acceptPlan(r, grouped);
                    return null;
                }
            }
            require(r.path("modelCalls").asInt()<30&&r.path("tokens").asInt()<tokenLimit,"模型预算耗尽");
            if("REPLANNING".equals(status)){require(replanning&&r.path("replans").asInt()<3,"重规划次数耗尽或未启用");r.put("replans",r.path("replans").asInt()+1);}
            r.put("status","PLANNING").put("planningAt",System.currentTimeMillis()).put("planningToken",UUID.randomUUID().toString()).put("modelCalls",r.path("modelCalls").asInt()+1);
            store.event(r,"PLANNING","正在根据真实结构生成可执行计划");
            try{
                return planningJob(r);
            }catch(IllegalArgumentException e){
                pause(r,"计划未生成或未通过验证："+e.getMessage());
                return null;
            }
        }
        if(r.has("call")){ObjectNode inFlight=(ObjectNode)r.get("call");if("CLAIMED".equals(inFlight.path("status").asText())){inFlight.put("status","UNKNOWN");store.call(r,inFlight);}pause(r,"SNAPSHOT_WRITE_BLOCKED: 在途写入先核实并取消，禁止重放");return null;}
        admitPlan(r.path("plan"),r);
        JsonNode steps=r.path("plan").path("steps");int index=r.path("stepIndex").asInt();
        if(index>=steps.size()){require("SAVED".equals(r.path("persistenceStatus").asText()),"最终草稿尚未保存");for(JsonNode s:steps)require("SUCCEEDED".equals(s.path("status").asText()),"存在未验证步骤");r.put("status","VERIFYING");store.event(r,"VERIFYING","所有有效步骤验证通过，正在检查最终保存版本");sameRevision(r);finish(r,"COMPLETED","计划步骤及整体验收已通过，最终工作草稿已保存");return null;}
        ObjectNode step=(ObjectNode)steps.get(index);JsonNode args=AgentPlan.resolve(step.path("inputBindings"),(ObjectNode)r.path("outputs"));String tool=step.path("tool").asText();step.put("status","RUNNING");
        if(!businessTools)require(!Arrays.asList("build_dataset","join_tables","aggregate_table","derive_columns").contains(tool),"业务计算工具未启用");
        ObjectNode call=obj().put("callId",UUID.randomUUID().toString()).put("stepId",step.path("stepId").asText()).put("tool",tool).put("argsHash",hash(args)).put("status","PENDING");call.set("args",args);if(!(("apply_actions".equals(tool)&&controlledWritesEnabled())||("write_result".equals(tool)&&resultWritesEnabled())))store.call(r,call);
        try{if("apply_actions".equals(tool)&&controlledWritesEnabled()){
                // No legacy proposal/receipt path is opened. The same controlled service also serves explicit action requests.
                controlled.prepareLocked(r,args.path("actions"),text(args,"overwrite"));
            }else if("write_result".equals(tool)&&resultWritesEnabled()){controlled.prepareResultLocked(r,args);
            }else if(AgentPlan.WRITES.contains(tool)){call.put("status","BLOCKED");store.call(r,call);step.put("status","BLOCKED");pause(r,"SNAPSHOT_WRITE_BLOCKED: A1 阻断完整 Snapshot 智能体写入，已保存结果保持不变");}
            else{ObjectNode out=tools.execute(r,tool,args,r.path("expectedSnapshot"));call.put("status","SUCCEEDED");call.set("result",out);store.call(r,call);completeStep(r,out);}
        }catch(IllegalArgumentException e){call.put("status","FAILED").put("error",e.getMessage());store.call(r,call);step.put("status","FAILED");r.put("lastError",e.getMessage());r.put("status",replanning&&r.path("replans").asInt()<3?"REPLANNING":"WAITING_USER");r.put("question",e.getMessage()+"。请补充字段或业务口径后继续。");store.event(r,"STEP_FAILED",e.getMessage());}
        saveStep(r,step);return null;
    }
    private void completeStep(ObjectNode r,ObjectNode output){ObjectNode step=(ObjectNode)r.path("plan").path("steps").get(r.path("stepIndex").asInt());step.put("status","SUCCEEDED");step.set("resultRefs",output);
        // 阶段 3：标量工具的输出以标量本身登记，让后续 {"$step":"Ex"} 直接解析为数值（而不是整个信封）。
        JsonNode scalar=ScalarTools.scalarValue(output);
        ((ObjectNode)r.path("outputs")).set(step.path("stepId").asText(),scalar==null?output:scalar);
        ((ArrayNode)r.path("completedSteps")).add(step.deepCopy());saveStep(r,step);r.put("stepIndex",r.path("stepIndex").asInt()+1);store.event(r,"STEP_SUCCEEDED",step.path("objective").asText()+"：程序验证通过");}
    private void saveStep(ObjectNode r,JsonNode step){store.db.update("insert into ai_agent_step(run_id,plan_version,step_id,status,definition_json) values (?,?,?,?,?) on duplicate key update status=values(status),definition_json=values(definition_json)",r.path("runId").asText(),r.path("planVersion").asInt(),step.path("stepId").asText(),step.path("status").asText(),step.toString());}
    static ObjectNode planningJob(ObjectNode run){
        ObjectNode job=obj();
        for(String field:Arrays.asList("runId","userId","fencingToken","planningToken","goal","allowOverwrite","constraints",
            "resultSheetAuthorization","completedSteps","lastError","writeScopes")){
            if(run.has(field))job.set(field,run.get(field).deepCopy());
        }
        job.set("catalog",AgentTools.catalog(run.path("expectedSnapshot")));
        return job;
    }
    static boolean planningStillCurrent(JsonNode persisted,JsonNode dispatched,long now){
        JsonNode deadline=persisted.path("deadline"),leftUser=persisted.path("userId"),rightUser=dispatched.path("userId"),leftFence=persisted.path("fencingToken"),rightFence=dispatched.path("fencingToken");
        return "PLANNING".equals(persisted.path("status").asText())&&persisted.path("runId").isTextual()&&persisted.path("runId").equals(dispatched.path("runId"))
            &&persisted.path("planningToken").isTextual()&&persisted.path("planningToken").equals(dispatched.path("planningToken"))
            &&leftUser.isIntegralNumber()&&rightUser.isIntegralNumber()&&leftUser.bigIntegerValue().equals(rightUser.bigIntegerValue())
            &&leftFence.isIntegralNumber()&&rightFence.isIntegralNumber()&&leftFence.bigIntegerValue().equals(rightFence.bigIntegerValue())
            &&deadline.isIntegralNumber()&&deadline.bigIntegerValue().compareTo(java.math.BigInteger.valueOf(now))>0;
    }
    private void plan(ObjectNode job,long user){String id=job.path("runId").asText();try{
        // A queued task may have timed out or been cancelled while another model call blocked.
        if(!planningStillCurrent(store.planningState(id),job,System.currentTimeMillis()))return;
        ObjectNode context=obj().put("goal",job.path("goal").asText()).put("allowOverwrite",job.path("allowOverwrite").asBoolean());context.set("constraints",job.path("constraints"));if(job.has("resultSheetAuthorization"))context.set("resultSheetAuthorization",job.path("resultSheetAuthorization"));context.set("catalog",job.path("catalog"));context.set("completedSteps",job.path("completedSteps"));context.put("lastError",job.path("lastError").asText());
        require(context.toString().length()<=contextLimit,"上下文超过预算，请缩小目标或开始新会话；完整历史已保留");
        context.set("writeScopes",job.path("writeScopes"));context.set("availableTools",JSON.valueToTree(availableTools()));
        List<Map<String,String>> messages=new ArrayList<>();Map<String,String> system=new HashMap<>();system.put("role","system");system.put("content",(resultWritesEnabled()?"分组明细必须用 build_dataset、aggregate_table、write_result、verify_result，禁止把数据集引用放入 setValues.values。build_dataset 可用 columns 指定字段名数组，skipBlankColumn 忽略该列为空的行。B9 开放单次有界 write_result，dataset 必须为上游数据集 $step 引用，明确现有目标 sheetId/range/overwrite，目标不得使用来源 Sheet，最多1000格（含表头），必须 verify_result kind:matches_write 精确匹配目标。不能与 apply_actions 或其他写回混排，写回后只允许验证；禁止隐式新 Sheet、highlight、字面 resultRef/sourceRevision。若上下文明确提供 resultSheetAuthorization，则只能单次 write_result 使用 dataset/newSheet/overwrite:confirmed，其中 newSheet 必须逐字段等于该授权，不生成 sheetId；新 Sheet 将原子创建并填充，之后 verify_result kind:matches_structure，sheetId 为授权 anchorSheetId、range 为锚点整表范围。没有该授权禁止 newSheet。":"")+(readDisplayEnabled()?ReadDisplayTools.CONTRACT:"")+(queryRowsEnabled()?AgentPlan.queryContract():"")+(queryRowsEnabled()?AgentPlan.scalarQueryFewShot():"")+AgentPlan.contract(formatActionsEnabled(),filterActionsEnabled(),formulaActionsEnabled(),mergeActionsEnabled(),structureActionsEnabled(),sheetActionsEnabled(),sheetRenameActionsEnabled(),sheetCopyActionsEnabled(),sheetDeleteActionsEnabled())+"重规划只生成剩余工作，不得重复已成功写入；已完成记录不可删除。当前计划必须独立可执行，需要的旧数据重新提取。"+(controlledWritesEnabled()&&!formatActionsEnabled()?"B1仅允许apply_actions中的setCell/setValues标量值；不得生成公式、样式、清空。目标必须在writeScopes之内，每次最多1000格。":""));messages.add(system);Map<String,String> userMessage=new HashMap<>();userMessage.put("role","user");userMessage.put("content",context.toString());messages.add(userMessage);
        LlmResponse response=llm.chat(messages);JsonNode parsed=parse(response.getContent());
        mutate(id,user,r->{if(!"PLANNING".equals(r.path("status").asText())||!r.path("planningToken").equals(job.path("planningToken")))return null;
            r.put("tokens",r.path("tokens").asInt()+response.getTotalTokens());require(r.path("tokens").asInt()<=tokenLimit,"token预算耗尽");
            if(blockUnsafeReplan(r))return null;
            acceptPlan(r, parsed);
            return null;
        });
    }catch(Exception e){mutate(id,user,r->{if("PLANNING".equals(r.path("status").asText())&&r.path("planningToken").equals(job.path("planningToken")))pause(r,"计划未生成或未通过验证："+e.getMessage());return null;});}}

    private void acceptPlan(ObjectNode r, JsonNode parsed) {
        if (parsed.has("question")) {
            r.put("status", "WAITING_USER").put("question", text(parsed, "question"));
            store.event(r, "WAITING_USER", r.path("question").asText());
            return;
        }
        try {
            admitPlan(parsed, r);
        } catch (IllegalArgumentException rejected) {
            pause(r, "计划未生成或未通过验证：" + rejected.getMessage());
            return;
        }
        for (JsonNode previous : r.path("plan").path("steps")) {
            if (!"SUCCEEDED".equals(previous.path("status").asText())) {
                ((ObjectNode)previous).put("status", "SUPERSEDED");
                saveStep(r, previous);
            }
        }
        int version = r.path("planVersion").asInt() + 1;
        // Extend the first accepted multi-step plan once, including the budget restarted by explicit approval.
        long deadline = r.path("deadline").asLong();
        if (version == 1 && parsed.path("steps").size() > 1 && complexTimeoutMs > timeoutMs
                && deadline > System.currentTimeMillis()) {
            r.put("deadline", Math.addExact(deadline, complexTimeoutMs - timeoutMs));
        }
        ObjectNode plan = parsed.deepCopy();
        plan.put("planId", UUID.randomUUID().toString()).put("planVersion", version)
            .put("changeReason", r.path("lastError").asText("初始计划"));
        for (JsonNode step : plan.path("steps")) ((ObjectNode)step).put("status", "PENDING");
        r.set("plan", plan);
        r.set("outputs", obj());
        r.put("planVersion", version).put("stepIndex", 0).put("status", "EXECUTING");
        r.remove("question");
        store.db.update("insert into ai_agent_plan(run_id,plan_version,definition_json,created_at) values (?,?,?,now(3))",
            text(r, "runId"), version, plan.toString());
        for (JsonNode step : plan.path("steps")) saveStep(r, step);
        store.event(r, "PLAN_READY", "计划第" + version + "版已通过契约校验");
    }
}
