package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;
import java.util.*;
import static com.ruoyi.ai.agent.AgentJson.*;

/** Workbook-scope create/validation against the isolated A1 database (A-2026-12-03). */
public class WorkbookScopeA1IsolationIT extends TestCase {
    private A1TestFixture f; private ControlledWriteService service; private long workbook; private ObjectNode ws;
    protected void setUp() throws Exception {
        if(!Boolean.getBoolean("a1.schema.prepared"))throw new IllegalStateException("Workbook scope tests require an existing isolated schema");
        f=new A1TestFixture();
        A1TestFixture.inject(f.guard,"enabled",true);
        service=new ControlledWriteService(new AgentStore(f.db),f.guard,f.workbooks,f.versions,f.tx.getTransactionManager());
        A1TestFixture.inject(service,"enabled",true);
        A1TestFixture.inject(f.runs,"controlled",service);
        workbook=f.seed(snapshot(31).toString());
        ws=f.runs.workspace(workbook,1);
    }
    private ObjectNode snapshot(int n){
        ObjectNode out=obj().put("id","book");ArrayNode order=arr();ObjectNode sheets=obj();
        for(int i=0;i<n;i++){String id="s"+i;order.add(id);sheets.set(id,obj().put("id",id).put("name","Sheet"+i).put("rowCount",10).put("columnCount",5).set("cellData",obj()));}
        out.set("sheetOrder",order);out.set("sheets",sheets);return out;
    }
    private ArrayNode fullScopes(int n){ArrayNode scopes=arr();for(int i=0;i<n;i++)scopes.add(obj().put("sheetId","s"+i).put("range","A1:E10"));return scopes;}
    private ObjectNode planRequest(String scopeMode,ArrayNode scopes){
        ObjectNode req=obj().put("requestId",UUID.randomUUID().toString()).put("goal","workbook scope").put("workbookId",workbook).put("branchId",ws.path("branchId").asLong())
            .put("expectedRevision",ws.path("revision").asText()).put("allowOverwrite",true)
            .put("activeSheetId","s0").put("expectedDraftVersion",ws.path("draftVersion").asLong()).put("expectedBranchVersion",ws.path("branchVersion").asLong()).put("loadedRevision",ws.path("loadedRevision").asText());
        req.set("writeScopes",scopes);
        if(scopeMode!=null)req.put("scopeMode",scopeMode);
        return req;
    }
    private void reject(Runnable task){try{task.run();fail("Unsafe create accepted");}catch(IllegalArgumentException expected){assertNotNull(expected.getMessage());}}
    public void testWorkbookScopePlanCreateIdempotentAndValidated(){
        ObjectNode req=planRequest("workbook",fullScopes(31));
        ObjectNode created=f.runs.create(req,1);
        assertEquals("QUEUED",created.path("status").asText());
        assertEquals(created.path("runId").asText(),f.runs.create(req,1).path("runId").asText());
        // Same requestId with different scopes must conflict, not silently diverge.
        ObjectNode changed=req.deepCopy();((ObjectNode)changed.path("writeScopes").get(0)).put("range","A1:E9");
        reject(()->f.runs.create(changed,1));
    }
    public void testWorkbookScopeRejectsSubsetAndLegacyThirtyLimit(){
        ArrayNode subset=fullScopes(30);reject(()->f.runs.create(planRequest("workbook",subset),1));
        // Default (no scopeMode) keeps the old 30-region limit for the same 31-sheet workbook.
        reject(()->f.runs.create(planRequest(null,fullScopes(31)),1));
    }
    public void testOrdinaryAiWorkbookScopeManifestAndLegacyLimit(){
        ObjectNode req=obj().put("requestId",UUID.randomUUID().toString()).put("entryPoint","ordinary-ai").put("goal","ordinary").put("workbookId",workbook).put("branchId",ws.path("branchId").asLong())
            .put("loadedRevision",ws.path("loadedRevision").asText()).put("expectedDraftVersion",ws.path("draftVersion").asLong()).put("expectedBranchVersion",ws.path("branchVersion").asLong())
            .put("activeSheetId","s0").put("overwrite","confirmed").put("scopeMode","workbook");
        req.set("writeScopes",fullScopes(31));
        ArrayNode actions=arr().add(obj().put("type","setCellForCell").put("schemaVersion","1.0").put("sheetId","s30").put("range","B2").put("value",42));
        req.set("actions",actions);
        ObjectNode run=service.create(req,1);
        assertEquals("EXECUTING",run.path("status").asText());
        // Without scopeMode, the same 31 scopes keep the old 30-region contract.
        ObjectNode legacy=req.deepCopy();legacy.put("requestId",UUID.randomUUID().toString());legacy.remove("scopeMode");
        reject(()->service.create(legacy,1));
    }
}
