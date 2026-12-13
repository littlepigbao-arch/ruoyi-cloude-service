package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;
import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * P01（2026-12-03 任务模式标量写入缺陷 → 阶段 3 新契约）。
 *
 * <p>旧基线断言"准入期把合法动态引用 {@code {"$step":"R"}} 当普通值拒绝"。阶段 3 按任务书 §4.2.3
 * 改为两段式时序：</p>
 * <ol>
 *   <li><b>准入期</b>（{@code AgentPlan.validateForRun → WriteManifest.createForPlan}）只校验引用形状、
 *       依赖声明、目标/范围/预算/覆盖/授权，不再因"仅接受标量值"拒绝；</li>
 *   <li><b>运行期</b>（{@code resolve} 之后 → {@code ControlledWriteService.prepareLocked → WriteManifest.create}）
 *       解析出的真实值必须是标量；对象/数组报新诊断码
 *       {@code CONTROLLED_UNSUPPORTED: 动态值未归约为标量（类型=object）}，与未解析引用区分。</li>
 * </ol>
 *
 * <p>纯离线：内存 snapshot，不连数据库、不连模型。</p>
 */
public class AgentPlanScalarAdmissionTest extends TestCase {
    private static final String OLD_SCALAR_MESSAGE = "仅接受标量值";
    private static final String NEW_DYNAMIC_MESSAGE = "动态值未归约为标量";

    private ObjectNode snapshot() {
        ObjectNode sheet = obj().put("id", "s").put("name", "Orders").put("rowCount", 20).put("columnCount", 10);
        sheet.set("cellData", obj());
        ObjectNode out = obj();
        out.set("sheets", obj().set("s", sheet));
        out.set("sheetOrder", arr().add("s"));
        return out;
    }

    private ArrayNode scopes() {
        return arr().add(obj().put("sheetId", "s").put("range", "A1:J20"));
    }

    /**
     * 计划: R=read_range, W=apply_actions(setCell B2 = {$step:R}), V=verify_result
     * W 的 value 在静态准入时尚未解析，正是现场报错的形态。
     */
    private ObjectNode planWithStepReferenceValue() {
        return (ObjectNode) parse("{\"steps\":["
            + "{\"stepId\":\"R\",\"tool\":\"read_range\",\"dependsOn\":[],"
            + "\"inputBindings\":{\"sheetId\":\"s\",\"range\":\"A1:B2\"},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]},"
            + "{\"stepId\":\"W\",\"tool\":\"apply_actions\",\"dependsOn\":[\"R\"],"
            + "\"inputBindings\":{\"overwrite\":\"empty-only\",\"actions\":[{\"schemaVersion\":\"2.0\","
            + "\"type\":\"setCell\",\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},"
            + "\"value\":{\"$step\":\"R\"}}]},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]},"
            + "{\"stepId\":\"V\",\"tool\":\"verify_result\",\"dependsOn\":[\"W\"],"
            + "\"inputBindings\":{\"write\":{\"$step\":\"W\"},\"sheetId\":\"s\",\"range\":\"B2\",\"kind\":\"non_empty\"},"
            + "\"verificationRules\":[{\"type\":\"tool_success\"}]}],"
            + "\"acceptanceCriteria\":["
            + "{\"type\":\"step_succeeded\",\"stepId\":\"R\"},"
            + "{\"type\":\"step_succeeded\",\"stepId\":\"W\"},"
            + "{\"type\":\"step_succeeded\",\"stepId\":\"V\"}]}");
    }

    private JsonNode actionsWithStepReference() {
        return parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\","
            + "\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},\"value\":{\"$step\":\"R\"}}]");
    }

    /** 准入期**不再**因"仅接受标量值"拒绝合法的已声明动态引用（P01 旧断言的替换）。 */
    public void testAdmissionAllowsDeclaredStepReferenceValue() {
        AgentPlan.validateForRun(planWithStepReferenceValue(), snapshot(), scopes(), "s", false, true);
        ObjectNode manifest = WriteManifest.createForPlan(snapshot(), actionsWithStepReference(), scopes(), "s", "empty-only", false, null);
        JsonNode cell = manifest.path("cells").get(0);
        assertTrue("准入期应把该格记录为动态值", cell.path("dynamicValue").asBoolean(false));
        assertEquals("R", cell.path("value").path("$step").asText());
        // 目标/范围/预算等静态契约仍在准入期校验（动态引用不等于放宽越界校验）。
        JsonNode outOfScope = parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\","
            + "\"target\":{\"sheetId\":\"s\",\"range\":\"K99\"},\"value\":{\"$step\":\"R\"}}]");
        try {
            WriteManifest.createForPlan(snapshot(), outOfScope, scopes(), "s", "empty-only", false, null);
            fail("动态引用不等于放宽目标越界校验");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("WRITE_SCOPE_INVALID"));
        }
    }

    /** 依赖声明仍必须存在：没有 dependsOn 的 $step 在准入期被拒（P04 引用未就绪的静态形态）。 */
    public void testAdmissionStillRejectsUndeclaredStepReference() {
        ObjectNode plan = planWithStepReferenceValue();
        ((ArrayNode) plan.path("steps").get(1).path("dependsOn")).removeAll();
        try {
            AgentPlan.validateForRun(plan, snapshot(), scopes(), "s", false, true);
            fail("未声明依赖的步骤引用必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("上游引用必须声明依赖"));
        }
    }

    /** 显式受控写入（无计划、无步骤）仍不接受未解析的 $step：它运行期无法被解析。 */
    public void testExplicitWriteManifestStillRejectsStepReference() {
        try {
            WriteManifest.create(snapshot(), actionsWithStepReference(), scopes(), "s", "empty-only", false);
            fail("显式写入不能接受未解析的步骤引用");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("CONTROLLED_UNSUPPORTED"));
            assertTrue("应区分未解析引用与未归约动态值: " + expected.getMessage(),
                expected.getMessage().contains("步骤引用"));
        }
    }

    /** 运行期：resolve 之后仍是对象 → 新诊断码（不是旧的"仅接受标量值"）。 */
    public void testResolvedNonScalarValueYieldsNewDiagnostic() {
        ObjectNode outputs = obj();
        ObjectNode upstream = obj().put("resultRef", "artifact-1").put("sourceRevision", "rev-1")
            .put("truncated", false).put("validation", "PASSED");
        upstream.set("dataSummary", obj().put("rowCount", 1));
        outputs.set("R", upstream);
        JsonNode resolved = AgentPlan.resolve(parse("{\"value\":{\"$step\":\"R\"}}"), outputs);
        JsonNode actions = parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\","
            + "\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"}}]");
        ((ObjectNode) actions.get(0)).set("value", resolved.path("value"));
        try {
            WriteManifest.create(snapshot(), actions, scopes(), "s", "empty-only", false);
            fail("对象不能作为单元格值写入");
        } catch (IllegalArgumentException expected) {
            assertTrue("应命中新诊断码: " + expected.getMessage(),
                expected.getMessage().contains("CONTROLLED_UNSUPPORTED"));
            assertTrue("应指明动态值未归约为标量: " + expected.getMessage(),
                expected.getMessage().contains(NEW_DYNAMIC_MESSAGE));
            assertTrue("应给出类型: " + expected.getMessage(), expected.getMessage().contains("类型=object"));
            assertFalse("不再使用旧的笼统消息: " + expected.getMessage(),
                expected.getMessage().contains(OLD_SCALAR_MESSAGE));
        }
        // 数组同样拒绝，并报 array。
        JsonNode arrayActions = parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCell\","
            + "\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},\"value\":[1,2]}]");
        try {
            WriteManifest.create(snapshot(), arrayActions, scopes(), "s", "empty-only", false);
            fail("数组不能作为单元格值写入");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("类型=array"));
        }
    }

    /** 解析期（AgentPlan.resolve）仍整块替换上游输出；这正是必须补标量提取契约的原因。 */
    public void testResolveReturnsWholeUpstreamOutputInsteadOfScalar() {
        ObjectNode outputs = obj();
        ObjectNode upstream = obj().put("resultRef", "artifact-1").put("sourceRevision", "rev-1")
            .put("truncated", false).put("validation", "PASSED");
        upstream.set("dataSummary", obj().put("rowCount", 1).set("columns", arr().add("数量")));
        outputs.set("R", upstream);
        JsonNode resolved = AgentPlan.resolve(parse("{\"value\":{\"$step\":\"R\"}}"), outputs);
        JsonNode value = resolved.path("value");
        assertFalse("解析后不应是标量（当前实现整块返回上游输出）", value.isValueNode());
        assertTrue("解析后应为上游完整结果对象", value.isObject());
        assertTrue("对象里包含 resultRef 等包装字段", value.has("resultRef"));
    }

    /** setCellForCell 保持原契约：只接受非 null 普通标量，不接受动态引用（本轮未放宽）。 */
    public void testSetCellForCellStillRequiresPlainScalar() {
        JsonNode actions = parse("[{\"schemaVersion\":\"2.0\",\"type\":\"setCellForCell\","
            + "\"target\":{\"sheetId\":\"s\",\"range\":\"B2\"},\"value\":{\"$step\":\"R\"}}]");
        try {
            WriteManifest.createForPlan(snapshot(), actions, scopes(), "s", "empty-only", false, null);
            fail("setCellForCell 不在本轮动态值白名单内");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("AI_CAPABILITY_BLOCKED"));
        }
    }
}
