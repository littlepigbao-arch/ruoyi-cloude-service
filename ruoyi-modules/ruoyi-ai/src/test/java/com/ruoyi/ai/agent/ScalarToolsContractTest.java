package com.ruoyi.ai.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import junit.framework.TestCase;

import java.math.BigDecimal;

import static com.ruoyi.ai.agent.AgentJson.*;

/**
 * 阶段 3 受限标量契约（P03/P04 的确定性单元证据）：{@code extract_scalar} 四个固定路径、
 * 唯一性/空值/非数值/未就绪/版本、以及 {@code compute_scalar} 的十进制四则运算。
 *
 * <p>纯离线：手工构造 query_rows 输出信封（字段与 {@code AgentTools.querySummary} 一致），
 * 不连数据库、不调模型、不启动执行栈。</p>
 */
public class ScalarToolsContractTest extends TestCase {
    private static final String REV = "rev-1";

    /** 与 AgentTools.envelope(tool=query_rows) 同形；hits 只放本页。 */
    private ObjectNode envelope(boolean complete, long matched, JsonNode matchedValue, JsonNode columnC) {
        ObjectNode summary = obj();
        summary.put("status", complete ? "COMPLETE" : "INCOMPLETE");
        summary.put("complete", complete);
        if (complete) {
            summary.putNull("reason");
        } else {
            summary.put("reason", "QUERY_BUDGET_EXCEEDED: 已扫描 10 个单元格，超过预算 0");
        }
        summary.set("totals", obj().put("matched", matched).put("returned", matched > 0 ? 1 : 0)
            .put("scannedRows", 6).put("scannedCells", 18).put("pageSize", 20).put("offset", 0));
        summary.set("pages", obj().put("pageSize", 20).put("offset", 0)
            .put("returned", matched > 0 ? 1 : 0).putNull("nextCursor"));
        summary.set("source", obj().put("revision", REV).put("digest", "digest").put("truncated", false));
        summary.set("query", obj());
        ArrayNode hits = arr();
        if (matched > 0) {
            ObjectNode hit = obj().put("sheetId", "s").put("row", 2).put("address", "B2")
                .put("matchedColumn", "B");
            hit.set("matchedValue", matchedValue == null ? NullNode.instance : matchedValue);
            ObjectNode values = obj();
            if (columnC != null) {
                values.set("C", columnC);
            }
            hit.set("values", values);
            hits.add(hit);
        }
        summary.set("hits", hits);
        summary.set("warnings", arr());
        ObjectNode out = obj().put("resultRef", "artifact-q").put("sourceRevision", REV)
            .put("truncated", false).put("validation", "PASSED");
        out.set("dataSummary", summary);
        return out;
    }

    private String code(Runnable task) {
        try {
            task.run();
            fail("应拒绝该标量提取/运算请求");
            return null;
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
            return expected.getMessage();
        }
    }

    public void testSelectWhitelistIsFixedAndNotAPathEvaluator() {
        for (String ok : new String[]{"totals.matched", "totals.returned", "hits.0.matchedValue",
            "hits.0.values.C", "hits.0.values.数量", "hits.0.values.金额 (元)"}) {
            assertTrue("应允许 " + ok, ScalarTools.isSelectAllowed(ok));
        }
        for (String bad : new String[]{"totals", "totals.matched.length", "$.totals.matched", "hits[0].matchedValue",
            "hits.0", "hits.0.values", "hits.0.values.a.b", "hits.1.matchedValue", "dataSummary.totals.matched",
            "totals.matched[0]", "", "totals.MATCHED", "../totals.matched"}) {
            assertFalse("不得接受任意路径表达式: " + bad, ScalarTools.isSelectAllowed(bad));
        }
    }

    public void testExtractTotalsMatchedIsUniqueAndDecimal() {
        ObjectNode result = ScalarTools.extract(envelope(true, 2, TextNode.valueOf("x"), IntNode.valueOf(7)),
            "totals.matched", REV);
        assertEquals(0, result.path("value").decimalValue().compareTo(new BigDecimal("2")));
        assertEquals("matched 天然唯一，不需要唯一性检查", 2L, result.path("matched").asLong());
        ObjectNode returned = ScalarTools.extract(envelope(true, 2, TextNode.valueOf("x"), IntNode.valueOf(7)),
            "totals.returned", REV);
        assertEquals(0, returned.path("value").decimalValue().compareTo(BigDecimal.ONE));
    }

    public void testTextNumberKeepsDecimalPrecisionWithoutDouble() {
        ObjectNode result = ScalarTools.extract(envelope(true, 1, TextNode.valueOf("x"), TextNode.valueOf("10.50")),
            "hits.0.values.C", REV);
        assertEquals(0, result.path("value").decimalValue().compareTo(new BigDecimal("10.50")));
        assertEquals("文本数字按十进制保留原精度", 2, result.path("value").decimalValue().scale());
        assertEquals("10.50", result.path("value").asText());
    }

    public void testHitsRequireExactlyOneMatch() {
        String many = code(() -> ScalarTools.extract(
            envelope(true, 2, TextNode.valueOf("x"), IntNode.valueOf(1)), "hits.0.values.C", REV));
        assertTrue(many, many.contains("SCALAR_NOT_UNIQUE"));
        String none = code(() -> ScalarTools.extract(
            envelope(true, 0, null, null), "hits.0.matchedValue", REV));
        assertTrue(none, none.contains("SCALAR_NOT_UNIQUE"));
        assertTrue("必须说明命中条数而不是静默取第一条", none.contains("0 条"));
    }

    public void testEmptyOrMissingSelectedFieldIsSourceEmpty() {
        String nullValue = code(() -> ScalarTools.extract(
            envelope(true, 1, NullNode.instance, IntNode.valueOf(1)), "hits.0.matchedValue", REV));
        assertTrue(nullValue, nullValue.contains("SCALAR_SOURCE_EMPTY"));
        String emptyText = code(() -> ScalarTools.extract(
            envelope(true, 1, TextNode.valueOf(""), TextNode.valueOf("  ")), "hits.0.values.C", REV));
        assertTrue(emptyText, emptyText.contains("SCALAR_SOURCE_EMPTY"));
        String missingColumn = code(() -> ScalarTools.extract(
            envelope(true, 1, TextNode.valueOf("x"), null), "hits.0.values.D", REV));
        assertTrue(missingColumn, missingColumn.contains("SCALAR_SOURCE_EMPTY"));
        ObjectNode noTotals = envelope(true, 1, IntNode.valueOf(1), IntNode.valueOf(1));
        ((ObjectNode) noTotals.path("dataSummary")).remove("totals");
        String missingTotals = code(() -> ScalarTools.extract(noTotals, "totals.matched", REV));
        assertTrue(missingTotals, missingTotals.contains("SCALAR_SOURCE_EMPTY"));
        // 非 query_rows 输出（没有 dataSummary）属于来源未就绪，不是"空值"。
        String notQuery = code(() -> ScalarTools.extract(
            obj().put("resultRef", "a").put("sourceRevision", REV), "totals.matched", REV));
        assertTrue(notQuery, notQuery.contains("SOURCE_NOT_READY"));
    }

    public void testNonNumericTextIsRejectedAndNeverCoercedToZero() {
        String text = code(() -> ScalarTools.extract(
            envelope(true, 1, TextNode.valueOf("功能A"), TextNode.valueOf("无")), "hits.0.values.C", REV));
        assertTrue(text, text.contains("SCALAR_NOT_NUMERIC"));
        String bool = code(() -> ScalarTools.extract(
            envelope(true, 1, BooleanNode.TRUE, IntNode.valueOf(1)), "hits.0.matchedValue", REV));
        assertTrue(bool, bool.contains("SCALAR_NOT_NUMERIC"));
    }

    public void testIncompleteOrStaleSourceIsNotExtracted() {
        String incomplete = code(() -> ScalarTools.extract(
            envelope(false, 0, null, null), "totals.matched", REV));
        assertTrue(incomplete, incomplete.contains("SOURCE_NOT_READY"));
        assertTrue("应带出上游未完成原因", incomplete.contains("QUERY_BUDGET_EXCEEDED"));
        String stale = code(() -> ScalarTools.extract(
            envelope(true, 1, IntNode.valueOf(1), IntNode.valueOf(1)), "totals.matched", "rev-2"));
        assertTrue(stale, stale.contains("SOURCE_STALE"));
        String notQuery = code(() -> ScalarTools.extract(
            obj().put("resultRef", "a").put("sourceRevision", REV).set("dataSummary", NullNode.instance),
            "totals.matched", REV));
        assertTrue(notQuery, notQuery.contains("SOURCE_NOT_READY"));
    }

    public void testSelectBeyondWhitelistIsRejectedAtRuntimeToo() {
        String invalid = code(() -> ScalarTools.extract(
            envelope(true, 1, IntNode.valueOf(1), IntNode.valueOf(1)), "totals.matched[0]", REV));
        assertTrue(invalid, invalid.contains("SCALAR_SELECT_INVALID"));
    }

    public void testComputeUsesDecimalArithmeticAndKeepsZero() {
        ObjectNode sum = ScalarTools.compute(parse("{\"op\":\"add\",\"left\":1,\"right\":2}"));
        assertEquals("既有精度规则：默认 scale=2", 2, sum.path("value").decimalValue().scale());
        assertEquals(0, sum.path("value").decimalValue().compareTo(new BigDecimal("3")));
        ObjectNode decimal = ScalarTools.compute(parse("{\"op\":\"add\",\"left\":0.1,\"right\":0.2,\"scale\":2}"));
        assertEquals(0, decimal.path("value").decimalValue().compareTo(new BigDecimal("0.30")));
        assertEquals(2, decimal.path("value").decimalValue().scale());
        ObjectNode zero = ScalarTools.compute(parse("{\"op\":\"subtract\",\"left\":2,\"right\":2,\"scale\":0}"));
        assertEquals("0 必须可正常流转", 0, zero.path("value").decimalValue().signum());
        ObjectNode product = ScalarTools.compute(parse("{\"op\":\"multiply\",\"left\":2,\"right\":2.5,\"scale\":2}"));
        assertEquals(0, product.path("value").decimalValue().compareTo(new BigDecimal("5.00")));
        ObjectNode quotient = ScalarTools.compute(parse("{\"op\":\"divide\",\"left\":10,\"right\":4,\"scale\":2}"));
        assertEquals(0, quotient.path("value").decimalValue().compareTo(new BigDecimal("2.50")));
    }

    public void testComputeRejectsDivideByZeroAndNonNumericOperands() {
        String divide = code(() -> ScalarTools.compute(parse("{\"op\":\"divide\",\"left\":1,\"right\":0}")));
        assertTrue(divide, divide.contains("SCALAR_DIVIDE_BY_ZERO"));
        String object = code(() -> ScalarTools.compute(parse("{\"op\":\"add\",\"left\":{\"a\":1},\"right\":2}")));
        assertTrue(object, object.contains("SCALAR_NOT_NUMERIC"));
        assertTrue("应说明类型", object.contains("object"));
        String text = code(() -> ScalarTools.compute(parse("{\"op\":\"add\",\"left\":\"3\",\"right\":2}")));
        assertTrue(text, text.contains("SCALAR_NOT_NUMERIC"));
        String op = code(() -> ScalarTools.compute(parse("{\"op\":\"pow\",\"left\":2,\"right\":2}")));
        assertTrue(op, op.contains("SCALAR_OP_INVALID"));
        String scale = code(() -> ScalarTools.compute(parse("{\"op\":\"add\",\"left\":1,\"right\":2,\"scale\":7}")));
        assertTrue(scale, scale.contains("SCALAR_SCALE_INVALID"));
    }

    /** 信封 + outputs 登记：标量步骤的 outputs 是数值本身，不是整块信封。 */
    public void testScalarEnvelopeRegistersBareScalarInOutputs() {
        ObjectNode result = ScalarTools.extract(envelope(true, 1, IntNode.valueOf(1), IntNode.valueOf(1)),
            "totals.matched", REV);
        ObjectNode toolOutput = AgentTools.envelope("artifact-e", REV, ScalarTools.EXTRACT_TOOL, result);
        assertTrue(toolOutput.path(ScalarTools.SCALAR_FIELD).isNumber());
        JsonNode registered = ScalarTools.scalarValue(toolOutput);
        assertNotNull("标量步骤运行时 outputs 登记数值本身", registered);
        assertTrue(registered.isNumber());
        assertEquals(0, registered.decimalValue().compareTo(BigDecimal.ONE));
        // 非标量工具输出不产生标量登记。
        assertNull(ScalarTools.scalarValue(AgentTools.envelope("artifact-r", REV, "query_rows",
            envelope(true, 1, IntNode.valueOf(1), IntNode.valueOf(1)))));
        // 对象/数组仍不是标量：写入校验必须报"未归约为标量"。
        assertNull(ScalarTools.scalarValue(obj().set(ScalarTools.SCALAR_FIELD, arr().add(1))));
    }
}
