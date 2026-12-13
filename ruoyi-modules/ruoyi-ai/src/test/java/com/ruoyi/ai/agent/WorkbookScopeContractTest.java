package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;
import java.util.*;
import static com.ruoyi.ai.agent.AgentJson.*;

/** Pure workbook-scope contract (A-2026-12-03). Never constructs a database fixture. */
public class WorkbookScopeContractTest extends TestCase {
    /** n sheets, each 10 rows x 5 columns; full-table rectangle is A1:E10. */
    private ObjectNode snapshot(int n){
        ObjectNode out=obj().put("id","book");ArrayNode order=arr();ObjectNode sheets=obj();
        for(int i=0;i<n;i++){
            String id="s"+i;order.add(id);
            sheets.set(id,obj().put("id",id).put("name","Sheet"+i).put("rowCount",10).put("columnCount",5).set("cellData",obj()));
        }
        out.set("sheetOrder",order);out.set("sheets",sheets);return out;
    }
    private ArrayNode fullScopes(int n){
        ArrayNode scopes=arr();
        for(int i=0;i<n;i++)scopes.add(obj().put("sheetId","s"+i).put("range","A1:E10"));
        return scopes;
    }
    private void reject(Runnable task){try{task.run();fail("Unsafe workbook scope accepted");}catch(IllegalArgumentException expected){assertNotNull(expected.getMessage());}}
    private void accepts(Runnable task){task.run();}

    public void testThirtyOneSheetsAcceptedInWorkbookMode(){
        accepts(()->WriteManifest.checkWorkbookScopes(fullScopes(31),snapshot(31)));
    }
    public void testTwoHundredSheetsAcceptedButTwoHundredOneRejected(){
        accepts(()->WriteManifest.checkWorkbookScopes(fullScopes(200),snapshot(200)));
        reject(()->WriteManifest.checkWorkbookScopes(fullScopes(201),snapshot(201)));
    }
    public void testSubsetMissingSheetOrNonMatchingCountRejected(){
        reject(()->WriteManifest.checkWorkbookScopes(fullScopes(30),snapshot(31)));
        ArrayNode missing=fullScopes(31);((ObjectNode)missing.get(5)).put("sheetId","s0");
        reject(()->WriteManifest.checkWorkbookScopes(missing,snapshot(31)));
        reject(()->WriteManifest.checkWorkbookScopes(arr().add(obj().put("sheetId","s0").put("range","A1:E10")),snapshot(2)));
    }
    public void testDuplicateSheetRejected(){
        ArrayNode dup=fullScopes(31);((ObjectNode)dup.get(7)).put("sheetId","s3");
        reject(()->WriteManifest.checkWorkbookScopes(dup,snapshot(31)));
    }
    public void testNonFullTableOrOutOfBoundsRangeRejected(){
        ArrayNode partial=fullScopes(31);((ObjectNode)partial.get(9)).put("range","A1:E9");
        reject(()->WriteManifest.checkWorkbookScopes(partial,snapshot(31)));
        ArrayNode overflow=fullScopes(31);((ObjectNode)overflow.get(9)).put("range","A1:E11");
        reject(()->WriteManifest.checkWorkbookScopes(overflow,snapshot(31)));
        ArrayNode wrongCol=fullScopes(31);((ObjectNode)wrongCol.get(9)).put("range","A1:F10");
        reject(()->WriteManifest.checkWorkbookScopes(wrongCol,snapshot(31)));
    }
    public void testOldThirtyRegionLimitUnchanged(){
        reject(()->WriteManifest.checkScopes(fullScopes(31),snapshot(31)));
        accepts(()->WriteManifest.checkScopes(fullScopes(30),snapshot(30)));
        // Old path remains permissive of full-table rectangles below the 30-region budget.
        accepts(()->WriteManifest.checkScopes(arr().add(obj().put("sheetId","s0").put("range","A1:E10")),snapshot(1)));
    }
}
