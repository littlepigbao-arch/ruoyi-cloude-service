package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.data.DatasetService;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

import static com.ruoyi.ai.agent.AgentJson.*;

/** Resolve the exact output rectangle from the current revision before write admission. */
final class GroupedQuantityPlan {
    private static final Pattern REQUEST = Pattern.compile(
        "(?:请)?(?:帮我)?(?:统计|汇总)(?:一下)?(.+?)(?:表)?(?:中|里|的)"
        + "(?:零组件名称(?:一共|共)?(?:有)?多少种[，,。]?(?:然后|再|并)?(?:将|把)?)?"
        + "(?:每一?种(?:零组件)?名称的数量(?:整理出来|汇总|合计|求和)?|按零组件名称(?:分组)?汇总数量)"
        + "[，,]?(?:并)?(?:写到|写入|写至)(.+?)(?:中|里)?[。！!]?");

    private GroupedQuantityPlan() {}

    static ObjectNode tryBuild(JsonNode run) {
        if (run.has("plan") || run.has("resultSheetAuthorization")
                || run.path("constraints").size() != 0 || run.path("completedSteps").size() != 0) return null;
        String goal = run.path("goal").asText();
        java.util.regex.Matcher request = REQUEST.matcher(goal.trim());
        if (!request.matches()) return null;
        JsonNode snapshot = run.path("expectedSnapshot");
        String source = sheetId(snapshot, request.group(1).trim());
        String target = sheetId(snapshot, request.group(2).trim());
        if (source == null || target == null || source.equals(target)) return null;

        int[] bounds = AgentTools.effectiveBounds(AgentTools.sheet(snapshot, source));
        ObjectNode data = obj().put("sheetId", source).put("range", ReadDisplayTools.a1(bounds))
            .put("headerRow", true).put("includeHidden", true).put("includeFiltered", true)
            .put("formulaPolicy", "reject").put("skipBlankColumn", "零组件名称");
        data.set("columns", arr().add("零组件名称").add("数量"));
        ObjectNode group = obj();
        group.set("dataset", obj().put("$step", "D"));
        group.set("groupBy", arr().add("零组件名称"));
        group.set("sums", arr().add("数量"));
        ObjectNode summary = DatasetService.aggregate(DatasetService.dataset(snapshot, data), group);
        int count = summary.path("rows").size();
        require(count > 0, "没有可汇总的非空零组件名称");
        require(2L * (count + 1) <= WriteManifest.MAX_WRITE_CELLS,
            "RESULT_WRITE_BUDGET: 共 " + count + " 种，含表头超过单次写入上限 " + WriteManifest.MAX_WRITE_CELLS + " 格");
        int rows = ResultWriteManifest.values(summary).size();
        String range = "A1:B" + rows;
        ObjectNode write = obj().put("sheetId", target).put("range", range)
            .put("overwrite", "empty-only");
        write.set("dataset", obj().put("$step", "G"));
        ObjectNode verify = obj().put("sheetId", target).put("range", range).put("kind", "matches_write");
        verify.set("write", obj().put("$step", "W"));

        ObjectNode plan = obj().put("goal", goal);
        add(plan, "D", "build_dataset", "读取非空零组件名称和数量", data, null);
        add(plan, "G", "aggregate_table", "按零组件名称汇总数量，共 " + (rows - 1) + " 种", group, "D");
        add(plan, "W", "write_result", "写入" + request.group(2).trim() + "的 " + range, write, "G");
        add(plan, "V", "verify_result", "回读核对 " + range, verify, "W");
        return plan;
    }

    /** Only the server-built, single result write is eligible for interactive approval. */
    static ObjectNode overwriteRequest(ObjectNode run, ObjectNode plan) {
        ObjectNode write = (ObjectNode) plan.at("/steps/2/inputBindings");
        String sheetId = text(write, "sheetId");
        String range = text(write, "range");
        JsonNode sheet = AgentTools.sheet(run.path("expectedSnapshot"), sheetId);
        int[] bounds = AgentTools.range(range);
        int occupied = 0;
        for (int row = bounds[0]; row <= bounds[2]; row++) {
            for (int col = bounds[1]; col <= bounds[3]; col++) {
                JsonNode cell = AgentTools.cell(sheet, row, col);
                if (cell.hasNonNull("v") || cell.hasNonNull("p")) occupied++;
            }
        }
        if (occupied == 0) return null;

        // The candidate is validated in isolation. No authority is granted to the run yet.
        write.put("overwrite", "confirmed");
        ObjectNode binding = obj();
        for (String key : new String[]{"runId", "userId", "workbookId", "branchId", "revision", "loadedRevision",
                "expectedBranchVersion", "expectedDraftVersion", "fencingToken", "writeScopes", "scopeMode"}) {
            binding.set(key, run.path(key));
        }
        binding.set("plan", plan);
        return obj().put("sheetName", text(sheet, "name")).put("range", range)
            .put("occupiedCount", occupied).put("token", WriteManifest.digest(binding));
    }

    private static String sheetId(JsonNode snapshot, String name) {
        String id = null;
        Iterator<Map.Entry<String, JsonNode>> sheets = snapshot.path("sheets").fields();
        while (sheets.hasNext()) {
            Map.Entry<String, JsonNode> sheet = sheets.next();
            if (!name.equals(sheet.getValue().path("name").asText())) continue;
            require(id == null, "工作表重名，请明确来源和目标");
            id = sheet.getKey();
        }
        return id;
    }

    private static void add(ObjectNode plan, String id, String tool, String objective, ObjectNode args, String dependency) {
        ObjectNode step = plan.withArray("steps").addObject().put("stepId", id).put("tool", tool)
            .put("objective", objective).put("executionMode", "fixed");
        step.set("inputBindings", args);
        step.set("dependsOn", dependency == null ? arr() : arr().add(dependency));
        step.putArray("verificationRules").addObject().put("type", "tool_success");
        plan.withArray("acceptanceCriteria").addObject().put("type", "step_succeeded").put("stepId", id);
    }
}
