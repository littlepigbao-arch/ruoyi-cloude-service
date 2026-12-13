package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.ruoyi.ai.agent.data.WorkbookQueryService;
import junit.framework.TestCase;

import java.math.BigDecimal;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 3 端到端（离线）价值链路：{@code query_rows → extract_scalar ×2 → compute_scalar add →
 * apply_actions setCell value={$step:S5} → 写入目标格}。
 *
 * <p>本类证明的是**确定性逻辑链路**：真实的 {@code WorkbookQueryService} 内核、真实的
 * {@code AgentPlan.validateForRun / resolve}、真实的 {@code ScalarTools} 与 {@code WriteManifest.create/apply}。
 * 不连数据库、不调模型、不启动浏览器；保存回执、版本 CAS、租约/fence 属于执行栈，需真实部署授权后验证。</p>
 *
 * <p>覆盖验收：P02（两数量相加写 H11）、P03（0 值、小数精度、setValues 动态矩阵）、
 * P04（空/不唯一/非数值/未就绪一律拒绝且不产生目标写入）、P05（范围/覆盖/越界/来源失效仍拒绝）。</p>
 */
public class ScalarWriteChainOfflineTest extends TestCase {
    private static final String SHEET = "s";
    private static final String FEATURE_A = "功能A";
    private static final String FEATURE_B = "功能B";
    private static final String FEATURE_NONE = "功能C";

    // ---------------------------------------------------------------- fixture

    private ObjectNode fixture() {
        ObjectNode sheet = obj().put("id", SHEET).put("name", "SSPL").put("rowCount", 100).put("columnCount", 10);
        ObjectNode cellData = obj();
        putRow(cellData, 0, new String[]{"ID", "功能", "数量"});
        putRow(cellData, 1, new String[]{"r1", FEATURE_A, "10"});
        putRow(cellData, 2, new String[]{"r2", FEATURE_A, "20"});
        putRow(cellData, 3, new String[]{"r3", FEATURE_A, "5"});
        putRow(cellData, 4, new String[]{"r4", FEATURE_B, "1"});
        putRow(cellData, 5, new String[]{"r5", FEATURE_B, "2"});
        sheet.set("cellData", cellData);
        ObjectNode out = obj();
        ObjectNode sheets = obj();
        sheets.set(SHEET, sheet);
        out.set("sheets", sheets);
        out.set("sheetOrder", arr().add(SHEET));
        return out;
    }

    private static void putRow(ObjectNode cellData, int rowIndex, String[] values) {
        ObjectNode row = obj();
        for (int i = 0; i < values.length; i++) {
            row.set(String.valueOf(i), obj().put("v", values[i]).put("t", 1));
        }
        cellData.set(String.valueOf(rowIndex), row);
    }

    private ArrayNode scopes() {
        return arr().add(obj().put("sheetId", SHEET).put("range", "A1:J100"));
    }

    private static JsonNode cell(JsonNode snapshot, int row, int column) {
        return snapshot.path("sheets").path(SHEET).path("cellData")
            .path(String.valueOf(row)).path(String.valueOf(column));
    }

    private static String code(Runnable task) {
        try {
            task.run();
            fail("该请求应被拒绝");
            return null;
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
            return expected.getMessage();
        }
    }

    // ---------------------------------------------------------------- plans

    private ObjectNode queryStep(String id, String feature) {
        ObjectNode step = obj().put("stepId", id).put("tool", "query_rows");
        step.set("dependsOn", arr());
        ObjectNode args = obj();
        args.set("sheetIds", arr().add(SHEET));
        args.put("headerRow", 1);
        ObjectNode where = obj();
        where.set("column", obj().put("letter", "B"));
        where.put("op", "equals");
        where.set("values", arr().add(feature));
        args.set("where", where);
        args.set("returnColumns", arr().add(obj().put("letter", "C")));
        args.put("pageSize", 20);
        step.set("inputBindings", args);
        step.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        return step;
    }

    private ObjectNode extractStep(String id, String source) {
        ObjectNode step = obj().put("stepId", id).put("tool", "extract_scalar");
        step.set("dependsOn", arr().add(source));
        ObjectNode args = obj();
        args.set("source", obj().put("$step", source));
        args.put("select", "totals.matched");
        step.set("inputBindings", args);
        step.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        return step;
    }

    private ObjectNode plan(ArrayNode steps) {
        ObjectNode plan = obj();
        plan.set("steps", steps);
        ArrayNode acceptance = arr();
        for (JsonNode step : steps) {
            acceptance.add(obj().put("type", "step_succeeded").put("stepId", step.path("stepId").asText()));
        }
        plan.set("acceptanceCriteria", acceptance);
        return plan;
    }

    /** P02：查功能A数量与功能B数量 → 相加 → 写 H11。scale=0，写整数 5。 */
    private ObjectNode p02Plan() {
        ArrayNode steps = arr();
        steps.add(queryStep("S1", FEATURE_A));
        steps.add(extractStep("S2", "S1"));
        steps.add(queryStep("S3", FEATURE_B));
        steps.add(extractStep("S4", "S3"));
        ObjectNode compute = obj().put("stepId", "S5").put("tool", "compute_scalar");
        compute.set("dependsOn", arr().add("S2").add("S4"));
        ObjectNode computeArgs = obj().put("op", "add").put("scale", 0);
        computeArgs.set("left", obj().put("$step", "S2"));
        computeArgs.set("right", obj().put("$step", "S4"));
        compute.set("inputBindings", computeArgs);
        compute.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        steps.add(compute);
        steps.add(writeStep("S6", "S5", "H11", obj().put("$step", "S5")));
        steps.add(verifyStep("S7", "S6", "H11"));
        return plan(steps);
    }

    /** P03：数量 0 可正常流转（提取 0 并直接写入 H12）。 */
    private ObjectNode zeroPlan() {
        ArrayNode steps = arr();
        steps.add(queryStep("Q1", FEATURE_NONE));
        steps.add(extractStep("E2", "Q1"));
        steps.add(writeStep("W3", "E2", "H12", obj().put("$step", "E2")));
        steps.add(verifyStep("V4", "W3", "H12"));
        return plan(steps);
    }

    /** P03：小数精度按 scale=2 HALF_UP（0.1+0.2 = 0.30），写入 H13。 */
    private ObjectNode decimalPlan() {
        ArrayNode steps = arr();
        ObjectNode compute = obj().put("stepId", "C1").put("tool", "compute_scalar");
        compute.set("dependsOn", arr());
        ObjectNode args = obj().put("op", "add").put("scale", 2);
        args.set("left", DecimalNode.valueOf(new BigDecimal("0.1")));
        args.set("right", DecimalNode.valueOf(new BigDecimal("0.2")));
        compute.set("inputBindings", args);
        compute.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        steps.add(compute);
        steps.add(writeStep("W2", "C1", "H13", obj().put("$step", "C1")));
        steps.add(verifyStep("V3", "W2", "H13"));
        return plan(steps);
    }

    /** P03：setValues 二维矩阵里允许动态引用，形状校验不变。 */
    private ObjectNode matrixPlan(boolean validShape) {
        ArrayNode steps = arr();
        steps.add(queryStep("Q1", FEATURE_A));
        steps.add(extractStep("E2", "Q1"));
        ObjectNode write = obj().put("stepId", "W3").put("tool", "apply_actions");
        write.set("dependsOn", arr().add("E2"));
        ObjectNode args = obj().put("overwrite", "empty-only");
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setValues");
        action.set("target", obj().put("sheetId", SHEET).put("range", "B20:C21"));
        ArrayNode values = arr();
        values.add(arr().add(obj().put("$step", "E2")).add(IntNode.valueOf(1)));
        if (validShape) {
            values.add(arr().add(IntNode.valueOf(2)).add(obj().put("$step", "E2")));
        }
        action.set("values", values);
        args.set("actions", arr().add(action));
        write.set("inputBindings", args);
        write.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        steps.add(write);
        steps.add(verifyStep("V4", "W3", "B20:C21"));
        return plan(steps);
    }

    private ObjectNode writeStep(String id, String dependsOn, String range, JsonNode value) {
        ObjectNode write = obj().put("stepId", id).put("tool", "apply_actions");
        write.set("dependsOn", arr().add(dependsOn));
        ObjectNode args = obj().put("overwrite", "empty-only");
        ObjectNode action = obj().put("schemaVersion", "2.0").put("type", "setCell");
        action.set("target", obj().put("sheetId", SHEET).put("range", range));
        action.set("value", value);
        args.set("actions", arr().add(action));
        write.set("inputBindings", args);
        write.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        return write;
    }

    private ObjectNode verifyStep(String id, String writeId, String range) {
        ObjectNode verify = obj().put("stepId", id).put("tool", "verify_result");
        verify.set("dependsOn", arr().add(writeId));
        ObjectNode args = obj().put("sheetId", SHEET).put("range", range).put("kind", "non_empty");
        args.set("write", obj().put("$step", writeId));
        verify.set("inputBindings", args);
        verify.set("verificationRules", arr().add(obj().put("type", "tool_success")));
        return verify;
    }

    // ---------------------------------------------------------------- deterministic runner

    private static final class ChainRun {
        ObjectNode snapshot;
        ObjectNode outputs = obj();
        ObjectNode manifest;
        JsonNode writeValue;
    }

    /**
     * 按计划顺序执行只读/标量/写入步骤；不模拟浏览器回执与保存 CAS。
     * 与 AgentRunService.advance 的顺序一致：先 admit，再逐步骤 resolve(inputBindings) 后执行。
     */
    private ChainRun runChain(JsonNode plan, ObjectNode snapshot) {
        AgentPlan.validateForRun(plan, snapshot, scopes(), SHEET, false, true);
        ChainRun run = new ChainRun();
        run.snapshot = snapshot.deepCopy();
        String revision = hash(snapshot);
        for (JsonNode step : plan.path("steps")) {
            String stepId = step.path("stepId").asText();
            String tool = step.path("tool").asText();
            JsonNode args = AgentPlan.resolve(step.path("inputBindings"), run.outputs);
            if ("query_rows".equals(tool)) {
                ObjectNode result = WorkbookQueryService.execute(run.snapshot, revision, args, new WorkbookQueryService.Budget());
                run.outputs.set(stepId, AgentTools.envelope("artifact-" + stepId, revision, tool, result));
            } else if (ScalarTools.EXTRACT_TOOL.equals(tool)) {
                ObjectNode result = ScalarTools.extract(args.path("source"), args.path("select").asText(), revision);
                run.outputs.set(stepId, ScalarTools.scalarValue(AgentTools.envelope("artifact-" + stepId, revision, tool, result)));
            } else if (ScalarTools.COMPUTE_TOOL.equals(tool)) {
                ObjectNode result = ScalarTools.compute(args);
                run.outputs.set(stepId, ScalarTools.scalarValue(AgentTools.envelope("artifact-" + stepId, revision, tool, result)));
            } else if ("apply_actions".equals(tool)) {
                run.writeValue = args.path("actions").get(0).path("value");
                run.manifest = WriteManifest.create(run.snapshot, args.path("actions"), scopes(), SHEET,
                    args.path("overwrite").asText(""), false);
                run.snapshot = WriteManifest.apply(run.snapshot, run.manifest);
                run.outputs.set(stepId, run.manifest);
            } else if ("verify_result".equals(tool)) {
                // 回读验证需要已保存的受控变更（执行栈），离线只确认解析后绑定到写步骤输出对象。
                assertTrue("验证步骤解析后必须绑定写步骤输出", args.path("write").isObject());
                run.outputs.set(stepId, obj().put("validated", true));
            } else {
                fail("未预期的工具: " + tool);
            }
        }
        return run;
    }

    // ---------------------------------------------------------------- P02

    public void testP02TwoCountsAddAndWriteH11() {
        ObjectNode snapshot = fixture();
        ChainRun run = runChain(p02Plan(), snapshot);

        assertEquals(0, run.outputs.path("S2").decimalValue().compareTo(new BigDecimal("3")));
        assertEquals(0, run.outputs.path("S4").decimalValue().compareTo(new BigDecimal("2")));
        assertTrue("compute 步骤的 outputs 必须是标量数值", run.outputs.path("S5").isNumber());
        assertEquals(0, run.outputs.path("S5").decimalValue().compareTo(new BigDecimal("5")));
        assertTrue("写入值必须是标量数值而不是对象", run.writeValue.isNumber());
        assertEquals(0, run.writeValue.decimalValue().compareTo(new BigDecimal("5")));

        JsonNode target = cell(run.snapshot, 10, 7);
        assertEquals("H11 写入两数量之和", 0, target.path("v").decimalValue().compareTo(new BigDecimal("5")));
        assertEquals("数字单元格类型为 2", 2, target.path("t").asInt());

        // 只写目标格：其余单元格与原始快照一致。
        for (int r = 0; r <= 20; r++) {
            for (int c = 0; c <= 9; c++) {
                if (r == 10 && c == 7) {
                    continue;
                }
                assertEquals("只允许写入 H11（" + r + "," + c + "）", cell(snapshot, r, c), cell(run.snapshot, r, c));
            }
        }
        assertEquals("写入不得改变 Sheet 顺序", snapshot.path("sheetOrder"), run.snapshot.path("sheetOrder"));
        assertTrue("写入不得改变 Sheet 声明尺寸",
            snapshot.path("sheets").path(SHEET).path("rowCount").equals(run.snapshot.path("sheets").path(SHEET).path("rowCount")));
    }

    // ---------------------------------------------------------------- P03

    public void testP03ZeroFlowsThroughAndIsWrittenAsNumber() {
        ChainRun run = runChain(zeroPlan(), fixture());
        assertEquals(0, run.outputs.path("E2").decimalValue().signum());
        assertTrue("0 必须作为数值流转，不得缺失/转空字符串", run.writeValue.isNumber());
        JsonNode target = cell(run.snapshot, 11, 7);
        assertEquals(0, target.path("v").decimalValue().signum());
        assertEquals("数字 0 的类型仍为 2", 2, target.path("t").asInt());
    }

    public void testP03DecimalPrecisionFollowsScale() {
        ChainRun run = runChain(decimalPlan(), fixture());
        BigDecimal value = run.outputs.path("C1").decimalValue();
        assertEquals("0.1+0.2 按 scale=2 得 0.30", 0, value.compareTo(new BigDecimal("0.30")));
        assertEquals(2, value.scale());
        JsonNode target = cell(run.snapshot, 12, 7);
        assertEquals(0, target.path("v").decimalValue().compareTo(new BigDecimal("0.30")));
        assertEquals("十进制精度不得被 double 改写", 2, target.path("v").decimalValue().scale());
    }

    public void testP03SetValuesMatrixAllowsDynamicCellsWithUnchangedShapeChecks() {
        ChainRun run = runChain(matrixPlan(true), fixture());
        assertEquals(0, cell(run.snapshot, 19, 1).path("v").decimalValue().compareTo(new BigDecimal("3")));
        assertEquals(1, cell(run.snapshot, 19, 2).path("v").asInt());
        assertEquals(2, cell(run.snapshot, 20, 1).path("v").asInt());
        assertEquals(0, cell(run.snapshot, 20, 2).path("v").decimalValue().compareTo(new BigDecimal("3")));

        // 形状校验不变：2x2 目标只给 1 行 → WRITE_SHAPE_INVALID。
        String rows = code(() -> AgentPlan.validateForRun(matrixPlan(false), fixture(), scopes(), SHEET, false, true));
        assertTrue(rows, rows.contains("WRITE_SHAPE_INVALID"));
        // 行内列数不符同样拒绝。
        ObjectNode badColumns = matrixPlan(true);
        ((ArrayNode) badColumns.path("steps").get(2).path("inputBindings").path("actions").get(0)
            .path("values").get(1)).removeAll();
        String columns = code(() -> AgentPlan.validateForRun(badColumns, fixture(), scopes(), SHEET, false, true));
        assertTrue(columns, columns.contains("WRITE_SHAPE_INVALID"));
    }

    // ---------------------------------------------------------------- P04

    private ObjectNode querySpec(String feature) {
        ObjectNode spec = obj();
        spec.set("sheetIds", arr().add(SHEET));
        spec.put("headerRow", 1);
        ObjectNode where = obj();
        where.set("column", obj().put("letter", "B"));
        where.put("op", "equals");
        where.set("values", arr().add(feature));
        spec.set("where", where);
        spec.set("returnColumns", arr().add(obj().put("letter", "C")));
        return spec;
    }

    public void testP04EmptyAndAmbiguousCountsAreRejectedWithoutTargetWrite() {
        ObjectNode snapshot = fixture();
        String revision = hash(snapshot);
        // 空结果：功能C 命中 0 条 → hits.0.* 不能唯一确定。
        ObjectNode empty = WorkbookQueryService.execute(snapshot, revision, querySpec(FEATURE_NONE),
            new WorkbookQueryService.Budget());
        ObjectNode emptyEnvelope = AgentTools.envelope("artifact-empty", revision, "query_rows", empty);
        String emptyCode = code(() -> ScalarTools.extract(emptyEnvelope, "hits.0.values.C", revision));
        assertTrue(emptyCode, emptyCode.contains("SCALAR_NOT_UNIQUE"));
        assertTrue("必须说明命中条数", emptyCode.contains("0 条"));
        // 多条命中：功能A 3 条 → 同样不唯一，不取第一条。
        ObjectNode many = WorkbookQueryService.execute(snapshot, revision, querySpec(FEATURE_A),
            new WorkbookQueryService.Budget());
        String manyCode = code(() -> ScalarTools.extract(
            AgentTools.envelope("artifact-many", revision, "query_rows", many), "hits.0.matchedValue", revision));
        assertTrue(manyCode, manyCode.contains("SCALAR_NOT_UNIQUE"));
        assertTrue("必须说明命中条数", manyCode.contains("3 条"));
        // 空/不唯一都不产生目标写入，也不被当作 0。
        assertFalse(cell(snapshot, 10, 7).hasNonNull("v"));
    }

    public void testP04NonNumericAndNotReadyAreRejectedWithoutGuessing() {
        // 非数值：单条命中的数量列是文本 "无"。
        ObjectNode sheet = obj().put("id", SHEET).put("name", "SSPL").put("rowCount", 50).put("columnCount", 10);
        ObjectNode cellData = obj();
        putRow(cellData, 0, new String[]{"ID", "功能", "数量"});
        putRow(cellData, 1, new String[]{"r1", FEATURE_A, "无"});
        sheet.set("cellData", cellData);
        ObjectNode snapshot = obj();
        ObjectNode sheets = obj();
        sheets.set(SHEET, sheet);
        snapshot.set("sheets", sheets);
        snapshot.set("sheetOrder", arr().add(SHEET));
        String revision = hash(snapshot);
        ObjectNode result = WorkbookQueryService.execute(snapshot, revision, querySpec(FEATURE_A),
            new WorkbookQueryService.Budget());
        ObjectNode envelope = AgentTools.envelope("artifact-text", revision, "query_rows", result);
        String notNumeric = code(() -> ScalarTools.extract(envelope, "hits.0.values.C", revision));
        assertTrue(notNumeric, notNumeric.contains("SCALAR_NOT_NUMERIC"));

        // 未就绪：预算为 0 的查询是 INCOMPLETE，不得提取（不放行、不当 0）。
        ObjectNode incomplete = WorkbookQueryService.execute(snapshot, revision, querySpec(FEATURE_A),
            new WorkbookQueryService.Budget(0, 0));
        ObjectNode incompleteEnvelope = AgentTools.envelope("artifact-inc", revision, "query_rows", incomplete);
        String notReady = code(() -> ScalarTools.extract(incompleteEnvelope, "totals.matched", revision));
        assertTrue(notReady, notReady.contains("SOURCE_NOT_READY"));
        assertFalse(cell(snapshot, 10, 7).hasNonNull("v"));
    }

    public void testP04UndeclaredOrUnsucceededReferenceIsRejected() {
        // 依赖未声明（引用未就绪的静态形态）：准入拒绝。
        ObjectNode badPlan = p02Plan();
        ((ArrayNode) badPlan.path("steps").get(1).path("dependsOn")).removeAll();
        String dependency = code(() -> AgentPlan.validateForRun(badPlan, fixture(), scopes(), SHEET, false, true));
        assertTrue(dependency, dependency.contains("上游引用必须声明依赖"));

        // 上游步骤未成功（outputs 缺失）：resolve 直接拒绝，不会凭空取值。
        String missing = code(() -> AgentPlan.resolve(
            parse("{\"source\":{\"$step\":\"S1\"},\"select\":\"totals.matched\"}"), obj()));
        assertTrue(missing, missing.contains("上游结果不可用"));

        // 引用非标量步骤作为写入值：运行期（resolve 出对象）被新诊断码拒绝。
        ObjectNode outputs = obj();
        outputs.set("Q1", AgentTools.envelope("artifact-q", "rev-1", "query_rows",
            WorkbookQueryService.execute(fixture(), "rev-1", querySpec(FEATURE_A), new WorkbookQueryService.Budget())));
        JsonNode resolved = AgentPlan.resolve(
            parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\",\"target\":{\"sheetId\":\"s\",\"range\":\"H11\"},"
                + "\"value\":{\"$step\":\"Q1\"}}]"), outputs);
        String nonScalar = code(() -> WriteManifest.create(fixture(), resolved, scopes(), SHEET, "empty-only", false));
        assertTrue(nonScalar, nonScalar.contains("动态值未归约为标量"));
    }

    // ---------------------------------------------------------------- P05

    /** P05 用的运行期动作：动态引用已由 resolve 归约为真实标量（与 prepareLocked 收到的形态一致）。 */
    private JsonNode resolvedP02Actions() {
        JsonNode actions = p02Plan().path("steps").get(5).path("inputBindings").path("actions").deepCopy();
        ((ObjectNode) actions.get(0)).set("value", IntNode.valueOf(5));
        return actions;
    }

    public void testP05ScopeOverwriteAndBoundsAreStillRejected() {
        ObjectNode snapshot = fixture();
        AgentPlan.validateForRun(p02Plan(), snapshot, scopes(), SHEET, false, true);
        JsonNode actions = resolvedP02Actions();
        // 未授权区域：A1:J9 不含 H11。
        String scope = code(() -> WriteManifest.create(snapshot, actions,
            arr().add(obj().put("sheetId", SHEET).put("range", "A1:J9")), SHEET, "empty-only", false));
        assertTrue(scope, scope.contains("WRITE_SCOPE_DENIED"));
        // 未授权覆盖：confirmed 但用户未授权。
        String overwrite = code(() -> WriteManifest.create(snapshot, actions, scopes(), SHEET, "confirmed", false));
        assertTrue(overwrite, overwrite.contains("WRITE_POLICY_DENIED"));
        // 目标已有内容且策略为 empty-only。
        ObjectNode occupied = snapshot.deepCopy();
        ((ObjectNode) occupied.path("sheets").path(SHEET)).with("cellData").with("10")
            .set("7", obj().put("v", "old").put("t", 1));
        String existing = code(() -> WriteManifest.create(occupied, actions, scopes(), SHEET, "empty-only", false));
        assertTrue(existing, existing.contains("WRITE_POLICY_DENIED"));
        // 目标越界/自动扩展。
        JsonNode outOfBounds = actions.deepCopy();
        ((ObjectNode) outOfBounds.get(0).path("target")).put("range", "H101");
        String bounds = code(() -> WriteManifest.create(snapshot, outOfBounds, scopes(), SHEET, "empty-only", false));
        assertTrue(bounds, bounds.contains("WRITE_SCOPE_INVALID"));
    }

    public void testP05FormulaProtectionAndStaleSourceAreStillRejected() {
        ObjectNode snapshot = fixture();
        JsonNode actions = resolvedP02Actions();
        // 公式工作簿仍整体拒绝。
        ObjectNode formula = snapshot.deepCopy();
        ((ObjectNode) formula.path("sheets").path(SHEET).path("cellData").path("0")).set("0",
            obj().put("v", "=A1").put("f", "=A1"));
        String formulaMessage = code(() -> WriteManifest.create(formula, actions, scopes(), SHEET, "empty-only", false));
        assertTrue(formulaMessage, formulaMessage.contains("B1 暂不处理含公式的工作簿"));
        // 保护规则仍拒绝。
        ObjectNode protectedBook = snapshot.deepCopy();
        protectedBook.set("resources", arr().add(obj().put("name", "SHEET_RANGE_PROTECTION_PLUGIN")
            .put("data", "{\"ranges\":[{\"startRow\":0}]}")));
        String protection = code(() -> WriteManifest.create(protectedBook, actions, scopes(), SHEET, "empty-only", false));
        assertTrue(protection, protection.contains("保护规则尚未支持"));
        // 来源失效：查询基于旧版本 → 提取拒绝（版本推进后必须重查，不能沿用旧数量）。
        String revision = hash(snapshot);
        ObjectNode result = WorkbookQueryService.execute(snapshot, revision, querySpec(FEATURE_A),
            new WorkbookQueryService.Budget());
        ObjectNode envelope = AgentTools.envelope("artifact-stale", revision, "query_rows", result);
        String stale = code(() -> ScalarTools.extract(envelope, "totals.matched", "rev-after-write"));
        assertTrue(stale, stale.contains("SOURCE_STALE"));
    }
}
