package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 3（任务书 §4.2.2/§4.2.3）受限标量提取与算术契约。
 *
 * <p>两个纯只读、确定性、无副作用的算子：</p>
 * <ul>
 *   <li>{@code extract_scalar}：从<b>上游 query_rows 输出</b>提取一个唯一数值。select 只接受四个固定路径
 *       {@code totals.matched} / {@code totals.returned} / {@code hits.0.matchedValue} /
 *       {@code hits.0.values.<列名>}；<b>不是</b>通用路径求值器，不做点号/方括号解析，不 eval、不 SQL、不 JS。
 *       {@code hits.0.*} 要求 {@code totals.matched == 1}，否则 {@code SCALAR_NOT_UNIQUE}（不取第一条）。</li>
 *   <li>{@code compute_scalar}：BigDecimal 十进制四则运算（add/subtract/multiply/divide），
 *       不执行表达式字符串。</li>
 * </ul>
 *
 * <p>失败码（诊断可区分）：{@code SCALAR_SELECT_INVALID}、{@code SOURCE_NOT_READY}、
 * {@code SOURCE_STALE}、{@code SCALAR_NOT_UNIQUE}、{@code SCALAR_SOURCE_EMPTY}、
 * {@code SCALAR_NOT_NUMERIC}、{@code SCALAR_DIVIDE_BY_ZERO}、{@code SCALAR_OP_INVALID}、
 * {@code SCALAR_SCALE_INVALID}。</p>
 *
 * <p>输出登记：工具信封里带 {@code $scalar}（number），运行期由 {@link AgentRunService} 把该步骤的
 * {@code outputs[stepId]} 登记为该标量本身，后续 {@code {"$step":"Ex"}} 解析出来就是数值。
 * 文本数字按十进制保留原精度（如 {@code "10.50"} → 10.50），不经 double。</p>
 */
public final class ScalarTools {
    /** 工具信封中的标量字段；只由 {@link AgentTools} 写入，供 outputs 登记与阶段 3 写入使用。 */
    public static final String SCALAR_FIELD = "$scalar";

    public static final String EXTRACT_TOOL = "extract_scalar";
    public static final String COMPUTE_TOOL = "compute_scalar";
    public static final String COUNT_DISTINCT_TOOL = "count_distinct";

    public static final Set<String> OPS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("add", "subtract", "multiply", "divide")));

    /** 唯一允许的四个提取路径；下列正则都是固定形状匹配，不含通用路径遍历。 */
    private static final Pattern TOTALS = Pattern.compile("^totals\\.(matched|returned)$");
    private static final Pattern HIT_MATCHED = Pattern.compile("^hits\\.0\\.matchedValue$");
    private static final Pattern HIT_VALUE = Pattern.compile("^hits\\.0\\.values\\.([^\\[\\].\\p{Cntrl}]{1,64})$");

    private static final int DEFAULT_SCALE = 2;
    private static final int MAX_SCALE = 6;

    private ScalarTools() {
    }

    /** 准入期白名单判定（纯函数，供 AgentPlan 与测试使用）。 */
    public static boolean isSelectAllowed(String select) {
        if (select == null) {
            return false;
        }
        return TOTALS.matcher(select).matches()
            || HIT_MATCHED.matcher(select).matches()
            || HIT_VALUE.matcher(select).matches();
    }

    /** 允许的 select 路径说明（写进证据/提示，避免模型猜路径）。 */
    public static String selectContract() {
        return "totals.matched | totals.returned | hits.0.matchedValue | hits.0.values.<列名>";
    }

    /**
     * 从上游查询信封提取唯一数值。
     *
     * @param source          上游步骤输出信封（{@code {resultRef,sourceRevision,...,dataSummary}}）
     * @param select          白名单路径
     * @param currentRevision 当前任务的来源版本；非空时要求与信封 sourceRevision 一致
     */
    public static ObjectNode extract(JsonNode source, String select, String currentRevision) {
        require(select != null && !select.trim().isEmpty(), "SCALAR_SELECT_INVALID: 缺少 select");
        require(isSelectAllowed(select), "SCALAR_SELECT_INVALID: 未注册的提取路径 " + select);
        require(source != null && source.isObject(), "SOURCE_NOT_READY: 上游结果不是可提取的对象");
        JsonNode summary = source.path("dataSummary");
        require(summary.isObject() && !summary.isMissingNode(), "SOURCE_NOT_READY: 上游结果不是 query_rows 输出");
        String revision = source.path("sourceRevision").asText("");
        require(!revision.trim().isEmpty(), "SOURCE_NOT_READY: 上游结果缺少来源版本");
        if (currentRevision != null && !currentRevision.trim().isEmpty()) {
            require(revision.equals(currentRevision), "SOURCE_STALE: 上游查询结果基于旧版本，请重新查询");
        }
        boolean complete = summary.path("complete").isBoolean() && summary.path("complete").asBoolean();
        String status = summary.path("status").asText("");
        require(complete && "COMPLETE".equals(status), "SOURCE_NOT_READY: 上游查询未完成"
            + (summary.path("reason").asText("").trim().isEmpty() ? "" : "（" + summary.path("reason").asText() + "）"));

        JsonNode totals = summary.path("totals");
        require(totals.isObject() && !totals.isMissingNode(), "SCALAR_SOURCE_EMPTY: 上游查询结果缺少 totals");
        JsonNode matchedNode = totals.path("matched");
        require(matchedNode.isIntegralNumber() && matchedNode.asLong() >= 0,
            "SCALAR_SOURCE_EMPTY: 上游查询结果缺少命中总数");
        long matched = matchedNode.asLong();

        Matcher totalsMatcher = TOTALS.matcher(select);
        if (totalsMatcher.matches()) {
            String field = totalsMatcher.group(1);
            JsonNode node = totals.path(field);
            BigDecimal value = decimalOf(node, "totals." + field);
            return out(select, value, matched, revision);
        }

        // hits.0.*：必须能唯一确定一条命中，否则拒绝（不取第一条、不当 0）。
        require(matched == 1, "SCALAR_NOT_UNIQUE: 命中 " + matched + " 条，无法唯一确定数量");
        JsonNode hits = summary.path("hits");
        require(hits.isArray() && hits.size() > 0, "SCALAR_SOURCE_EMPTY: 上游结果页没有命中行");
        JsonNode hit = hits.get(0);
        if (HIT_MATCHED.matcher(select).matches()) {
            BigDecimal value = decimalOf(hit.path("matchedValue"), "hits.0.matchedValue");
            return out(select, value, matched, revision);
        }
        Matcher valueMatcher = HIT_VALUE.matcher(select);
        require(valueMatcher.matches(), "SCALAR_SELECT_INVALID: 未注册的提取路径 " + select);
        String column = valueMatcher.group(1);
        JsonNode values = hit.path("values");
        require(values.isObject() && values.has(column), "SCALAR_SOURCE_EMPTY: 命中行没有列 " + column);
        BigDecimal value = decimalOf(values.path(column), "hits.0.values." + column);
        return out(select, value, matched, revision);
    }

    /**
     * 十进制四则运算。参数必须是运行时已解析的数值节点（上游标量步骤已由 AgentPlan.resolve 替换）。
     * 省略 scale 时沿用既有精度规则（derive_columns 的默认 2，HALF_UP）。
     */
    public static ObjectNode compute(JsonNode args) {
        require(args != null && args.isObject(), "SCALAR_OP_INVALID: 参数必须是对象");
        String op = args.path("op").asText("");
        require(OPS.contains(op), "SCALAR_OP_INVALID: 未注册标量运算 " + op);
        int scale = DEFAULT_SCALE;
        if (args.has("scale") && !args.path("scale").isMissingNode() && !args.path("scale").isNull()) {
            JsonNode node = args.path("scale");
            require(node.isIntegralNumber() && node.asInt() >= 0 && node.asInt() <= MAX_SCALE,
                "SCALAR_SCALE_INVALID: 小数精度必须0至6");
            scale = node.asInt();
        }
        BigDecimal left = operand(args.path("left"), "left");
        BigDecimal right = operand(args.path("right"), "right");
        BigDecimal value;
        switch (op) {
            case "add":
                value = left.add(right);
                break;
            case "subtract":
                value = left.subtract(right);
                break;
            case "multiply":
                value = left.multiply(right);
                break;
            case "divide":
                require(right.signum() != 0, "SCALAR_DIVIDE_BY_ZERO: 除数不能为0");
                value = left.divide(right, scale, RoundingMode.HALF_UP);
                break;
            default:
                throw new IllegalArgumentException("SCALAR_OP_INVALID: 未注册标量运算 " + op);
        }
        value = value.setScale(scale, RoundingMode.HALF_UP);
        ObjectNode out = obj().put("kind", COMPUTE_TOOL).put("op", op).put("scale", scale);
        out.set("left", DecimalNode.valueOf(left));
        out.set("right", DecimalNode.valueOf(right));
        out.set("value", DecimalNode.valueOf(value));
        return out;
    }

    /** 结果对象是否为标量工具的输出（用于信封登记与 outputs 提取）。 */
    public static boolean isScalarResult(JsonNode result) {
        if (result == null || !result.isObject()) {
            return false;
        }
        String kind = result.path("kind").asText("");
        return isScalarTool(kind) && result.path("value").isNumber();
    }

    static boolean isScalarTool(String tool) {
        return EXTRACT_TOOL.equals(tool) || COMPUTE_TOOL.equals(tool) || COUNT_DISTINCT_TOOL.equals(tool);
    }

    /** 结果对象里的标量值节点；非标量结果为 null。 */
    public static JsonNode valueOf(JsonNode result) {
        return isScalarResult(result) ? result.path("value").deepCopy() : null;
    }

    /** 工具信封里的标量节点；非标量步骤为 null（用于 outputs 登记）。 */
    public static JsonNode scalarValue(JsonNode toolOutput) {
        if (toolOutput == null || !toolOutput.isObject()) {
            return null;
        }
        JsonNode scalar = toolOutput.path(SCALAR_FIELD);
        return scalar.isNumber() || scalar.isTextual() ? scalar.deepCopy() : null;
    }

    private static ObjectNode out(String select, BigDecimal value, long matched, String revision) {
        ObjectNode out = obj().put("kind", EXTRACT_TOOL).put("select", select).put("matched", matched)
            .put("sourceRevision", revision);
        out.set("value", DecimalNode.valueOf(value));
        return out;
    }

    private static BigDecimal operand(JsonNode node, String what) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            throw new IllegalArgumentException("SCALAR_SOURCE_EMPTY: 运算操作数 " + what + " 为空");
        }
        if (!node.isNumber()) {
            throw new IllegalArgumentException("SCALAR_NOT_NUMERIC: 运算操作数 " + what + " 不是数值（类型="
                + type(node) + "）");
        }
        return node.decimalValue();
    }

    private static BigDecimal decimalOf(JsonNode node, String what) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            throw new IllegalArgumentException("SCALAR_SOURCE_EMPTY: " + what + " 为空");
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isBoolean() || node.isContainerNode()) {
            throw new IllegalArgumentException("SCALAR_NOT_NUMERIC: " + what + " 不是数值（类型=" + type(node) + "）");
        }
        String text = node.asText().trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("SCALAR_SOURCE_EMPTY: " + what + " 为空");
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException notNumeric) {
            throw new IllegalArgumentException("SCALAR_NOT_NUMERIC: " + what + " 不是十进制数值");
        }
    }

    private static String type(JsonNode node) {
        return node.isObject() ? "object" : node.isArray() ? "array"
            : node.getNodeType().name().toLowerCase(Locale.ROOT);
    }
}
