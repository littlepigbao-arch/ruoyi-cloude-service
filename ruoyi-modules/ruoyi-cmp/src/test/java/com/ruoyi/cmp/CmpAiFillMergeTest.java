package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.cmp.service.CmpAiFillMerge;
import junit.framework.TestCase;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;


/**
 * TASK-CMP-AI-FILL-05 T3：Java 归并器对 T1 参考规格（merge-expected.json 八场景）
 * 的逐项对照。
 *
 * 输入与期望全部来自 T1 归档快照（test/resources/cmp-ai-fill-05，r8 复核 PASS 版）：
 * 场景 A/B 的决策来自 sample-response-ok.json，块映射来自 parsed-structure.json；
 * 场景 C/D/E/F/G 的决策、合成块映射、保护态均内嵌在 merge-expected.json。
 * 两个实现（Python merge_ref / Java CmpAiFillMerge）必须对同一输入复现相同输出。
 *
 * @author ruoyi
 */
public class CmpAiFillMergeTest extends TestCase
{
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode resource(String name) throws Exception
    {
        try (InputStream in = getClass().getResourceAsStream("/cmp-ai-fill-05/" + name))
        {
            if (in == null)
            {
                throw new IllegalStateException("缺少 T1 规格快照：" + name);
            }
            return mapper.readTree(in);
        }
    }

    private List<CmpAiFillMerge.Decision> decisionsOf(JsonNode arr)
    {
        List<CmpAiFillMerge.Decision> out = new ArrayList<>();
        for (JsonNode d : arr)
        {
            List<String> secs = new ArrayList<>();
            for (JsonNode s : d.path("sectionIds"))
            {
                secs.add(s.asText());
            }
            out.add(new CmpAiFillMerge.Decision(
                    d.path("propertyId").asText(),
                    d.path("decision").asText(),
                    secs,
                    d.path("reasonCode").asText()));
        }
        return out;
    }

    /** 从已核验解析结构构建 {sectionId: [directBlockId,...]}。 */
    private Map<String, List<String>> blockMapOf(JsonNode structure) throws CmpExceptionProbe
    {
        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        JsonNode sections = structure.path("sections");
        if (!sections.isArray() || sections.size() != 29)
        {
            throw new CmpExceptionProbe("解析结构 29 节不符：" + sections.size());
        }
        for (JsonNode s : sections)
        {
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : s.path("directBlockIds"))
            {
                blocks.add(b.asText());
            }
            blockMap.put(s.path("sectionId").asText(), blocks);
        }
        return blockMap;
    }

    private static class CmpExceptionProbe extends RuntimeException
    {
        CmpExceptionProbe(String m)
        {
            super(m);
        }
    }

    /** r9：保护占用展开为块集合并集（与权威 items[].blockId 口径等价）。 */
    private java.util.Set<String> occupiedBlocksOf(JsonNode priorOccupancy,
                                                   Map<String, List<String>> blockMap)
    {
        java.util.Set<String> out = new LinkedHashSet<>();
        Iterator<Map.Entry<String, JsonNode>> it = priorOccupancy.fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            for (JsonNode s : e.getValue())
            {
                List<String> blocks = blockMap.get(s.asText());
                if (blocks != null)
                {
                    out.addAll(blocks);
                }
            }
        }
        return out;
    }

    private List<String> allPropsOf(JsonNode formalTree)
    {
        List<String> out = new ArrayList<>();
        for (JsonNode g : formalTree)
        {
            for (JsonNode leaf : g.path("children"))
            {
                out.add(leaf.path("propertyId").asText());
            }
        }
        return out;
    }

    /** 断言 Java 归并输出与 T1 期望的逐项最终状态与计数完全一致。 */
    private void assertMatches(CmpAiFillMerge.Outcome outcome, JsonNode expected,
                               Map<String, String> prior, java.util.Set<String> occupiedBlocks,
                               Map<String, List<String>> blockMap, List<String> allProps,
                               Set<String> knownSections, List<CmpAiFillMerge.Decision> decisions,
                               String label)
    {
        Map<String, String> want = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("finalStates").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            want.put(e.getKey(), e.getValue().asText());
        }
        assertEquals(label + " 逐项最终状态", want,  outcome.finalStates);
        for (String st : CmpAiFillMerge.ALL_STATES)
        {
            assertEquals(label + " 计数 " + st, expected.path("counts").path(st).asInt(), 
                    outcome.counts.get(st).intValue());
        }
        // 汇总恒等：四态合计 = 正式条目数 = 54
        int total = 0;
        for (String st : CmpAiFillMerge.ALL_STATES)
        {
            total += outcome.counts.get(st);
        }
        assertEquals(label + " 四态合计", allProps.size(),  total);
        // 逆序（决策列表）结果完全一致：冲突判定与顺序无关（r3/r4）
        List<CmpAiFillMerge.Decision> reversed = new ArrayList<>(decisions);
        java.util.Collections.reverse(reversed);
        List<String> reversedProps = new ArrayList<>(allProps);
        java.util.Collections.reverse(reversedProps);
        CmpAiFillMerge.Outcome rev = CmpAiFillMerge.merge(reversed, prior, occupiedBlocks,
                blockMap, reversedProps, knownSections);
        assertEquals(label + " 逆序逐项一致", outcome.finalStates,  rev.finalStates);
        assertEquals(label + " 逆序计数一致", outcome.counts,  rev.counts);
    }

    public void testscenarioA_realResponseNoPrior() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode response = resource("sample-response-ok.json");
        JsonNode structure = resource("parsed-structure.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioA");

        Map<String, List<String>> blockMap = blockMapOf(structure);
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        assertEquals(54, allProps.size());
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(response.path("decisions"));
        assertEquals(20, decisions.size());

        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known);
        assertMatches(outcome, expected, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known, decisions, "场景A");
        // r2 实算口径：AI 草稿 13 + 待人工 41 = 54；拒绝明细含 0028 EMPTY_SECTION
        assertEquals(13, outcome.counts.get(CmpAiFillMerge.STATE_AI_FILLED).intValue());
        assertEquals(41, outcome.counts.get(CmpAiFillMerge.STATE_MANUAL_REQUIRED).intValue());
        assertTrue(outcome.rejections.stream().anyMatch(r ->
                "CMP-REQ-0028".equals(r.propertyId) && "EMPTY_SECTION".equals(r.reason)));
    }

    public void testscenarioB_priorProtected() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode response = resource("sample-response-ok.json");
        JsonNode structure = resource("parsed-structure.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioB");

        Map<String, List<String>> blockMap = blockMapOf(structure);
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(response.path("decisions"));

        Map<String, String> prior = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("prior").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            prior.put(e.getKey(), e.getValue().asText());
        }

        java.util.Set<String> occupiedBlocks = occupiedBlocksOf(
                expected.path("priorOccupancy"), blockMap);
        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, prior, occupiedBlocks, blockMap, allProps, known);
        assertMatches(outcome, expected, prior, occupiedBlocks, blockMap, allProps, known,
                decisions, "场景B");
        assertEquals(1, outcome.counts.get(CmpAiFillMerge.STATE_SAVED).intValue());
        assertEquals(1, outcome.counts.get(CmpAiFillMerge.STATE_MANUAL_DRAFT).intValue());
        assertEquals(11, outcome.counts.get(CmpAiFillMerge.STATE_AI_FILLED).intValue());
        assertEquals(41, outcome.counts.get(CmpAiFillMerge.STATE_MANUAL_REQUIRED).intValue());
    }

    public void testscenarioC_blockOccupancyConflicts() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioC");

        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("syntheticBlockMap").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : e.getValue())
            {
                blocks.add(b.asText());
            }
            blockMap.put(e.getKey(), blocks);
        }
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(expected.path("decisions"));

        Map<String, String> prior = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> pit = expected.path("prior").fields();
        while (pit.hasNext())
        {
            Map.Entry<String, JsonNode> e = pit.next();
            prior.put(e.getKey(), e.getValue().asText());
        }

        java.util.Set<String> occupiedBlocks = occupiedBlocksOf(
                expected.path("priorOccupancy"), blockMap);
        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, prior, occupiedBlocks, blockMap, allProps, known);
        assertMatches(outcome, expected, prior, occupiedBlocks, blockMap, allProps, known,
                decisions, "场景C");
        // r7：撞保护占用块的候选独立失格（PROTECTED_OCCUPIED），不产生误伤
        Set<String> protectedOut = new LinkedHashSet<>();
        for (CmpAiFillMerge.Rejection r : outcome.rejections)
        {
            if ("PROTECTED_OCCUPIED".equals(r.detail))
            {
                protectedOut.add(r.propertyId);
            }
        }
        assertTrue("撞保护占用块的三条候选独立失格：" + protectedOut, protectedOut.containsAll(
                java.util.Arrays.asList("CMP-REQ-0004", "CMP-REQ-0010", "CMP-REQ-0017")));
        // 纯跨条目竞争（无保护占用）：0006+0024 共享 B004 → 双方 MULTI_CLAIM
        Set<String> multi = new LinkedHashSet<>();
        for (CmpAiFillMerge.Rejection r : outcome.rejections)
        {
            if ("MULTI_CLAIM".equals(r.detail))
            {
                multi.add(r.propertyId);
            }
        }
        assertTrue("共享 B004 双方 MULTI_CLAIM：" + multi, multi.containsAll(java.util.Arrays.asList("CMP-REQ-0006", "CMP-REQ-0024")));
    }

    public void testscenarioD_illegalNoCrowdOut() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioD");

        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("syntheticBlockMap") != null
                && expected.path("syntheticBlockMap").isObject()
                ? expected.path("syntheticBlockMap").fields() : java.util.Collections.emptyIterator();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : e.getValue())
            {
                blocks.add(b.asText());
            }
            blockMap.put(e.getKey(), blocks);
        }
        if (blockMap.isEmpty())
        {
            // 场景 D 用真实解析块映射
            JsonNode structure = resource("parsed-structure.json");
            for (JsonNode s : structure.path("sections"))
            {
                List<String> blocks = new ArrayList<>();
                for (JsonNode b : s.path("directBlockIds"))
                {
                    blocks.add(b.asText());
                }
                blockMap.put(s.path("sectionId").asText(), blocks);
            }
        }
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(expected.path("decisions"));

        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known);
        assertMatches(outcome, expected, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known, decisions, "场景D");
        // r4：非法 9999 只进审计不进最终映射；合法 0003 仍 AI_FILLED
        assertEquals(CmpAiFillMerge.STATE_AI_FILLED, outcome.finalStates.get("CMP-REQ-0003"));
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, outcome.finalStates.get("CMP-REQ-0004"));
        assertTrue(outcome.rejections.stream().anyMatch(r ->
                "CMP-REQ-9999".equals(r.propertyId) && "UNKNOWN_PROPERTY".equals(r.reason)));
        assertTrue(!outcome.finalStates.containsKey("CMP-REQ-9999"));
    }

    public void testscenarioE_malformedCombination() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioE");

        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        JsonNode structure = resource("parsed-structure.json");
        for (JsonNode s : structure.path("sections"))
        {
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : s.path("directBlockIds"))
            {
                blocks.add(b.asText());
            }
            blockMap.put(s.path("sectionId").asText(), blocks);
        }
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(expected.path("decisions"));

        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known);
        assertMatches(outcome, expected, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known, decisions, "场景E");
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, outcome.finalStates.get("CMP-REQ-0001"));
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, outcome.finalStates.get("CMP-REQ-0003"));
        assertEquals(CmpAiFillMerge.STATE_AI_FILLED, outcome.finalStates.get("CMP-REQ-0046"));
    }

    public void testscenarioF_emptyCandidateNotCrowding() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioF");

        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("syntheticBlockMap").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : e.getValue())
            {
                blocks.add(b.asText());
            }
            blockMap.put(e.getKey(), blocks);
        }
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(expected.path("decisions"));

        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known);
        assertMatches(outcome, expected, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known, decisions, "场景F");
        assertEquals(CmpAiFillMerge.STATE_AI_FILLED, outcome.finalStates.get("CMP-REQ-0001"));
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, outcome.finalStates.get("CMP-REQ-0004"));
    }

    public void testscenarioG_protectedOccupiedNotCrowding() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioG");

        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = expected.path("syntheticBlockMap").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : e.getValue())
            {
                blocks.add(b.asText());
            }
            blockMap.put(e.getKey(), blocks);
        }
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(expected.path("decisions"));

        Map<String, String> prior = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> pit = expected.path("prior").fields();
        while (pit.hasNext())
        {
            Map.Entry<String, JsonNode> e = pit.next();
            prior.put(e.getKey(), e.getValue().asText());
        }

        java.util.Set<String> occupiedBlocks = occupiedBlocksOf(
                expected.path("priorOccupancy"), blockMap);
        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, prior, occupiedBlocks, blockMap, allProps, known);
        assertMatches(outcome, expected, prior, occupiedBlocks, blockMap, allProps, known,
                decisions, "场景G");
        assertEquals(CmpAiFillMerge.STATE_AI_FILLED, outcome.finalStates.get("CMP-REQ-0001"));
        assertEquals(CmpAiFillMerge.STATE_MANUAL_DRAFT, outcome.finalStates.get("CMP-REQ-0002"));
        assertEquals(CmpAiFillMerge.STATE_MANUAL_REQUIRED, outcome.finalStates.get("CMP-REQ-0004"));
    }

    public void testscenarioEmptyResponse() throws Exception
    {
        JsonNode request = resource("sample-request.json");
        JsonNode emptyResp = resource("sample-response-empty.json");
        JsonNode structure = resource("parsed-structure.json");
        JsonNode expected = resource("merge-expected.json").path("scenarioEmpty");

        Map<String, List<String>> blockMap = blockMapOf(structure);
        Set<String> known = new LinkedHashSet<>(blockMap.keySet());
        List<String> allProps = allPropsOf(request.path("formalTree"));
        List<CmpAiFillMerge.Decision> decisions = decisionsOf(emptyResp.path("decisions"));
        assertTrue(decisions.isEmpty());

        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, new LinkedHashMap<>(), new LinkedHashSet<String>(),
                blockMap, allProps, known);
        assertEquals(expected.path("noPrior").path("finalStates"), mapper.valueToTree(outcome.finalStates));
        assertEquals(54, outcome.counts.get(CmpAiFillMerge.STATE_MANUAL_REQUIRED).intValue());
        assertEquals(0, outcome.counts.get(CmpAiFillMerge.STATE_AI_FILLED).intValue());

        // 带场景 B 保护（已有保存 0001 + 人工草稿 0004，真实块映射）：
        // SAVED 1 + MANUAL_DRAFT 1 + 待人工 52——保护不受空响应影响，
        // 遗漏规则（NO_AI_DECISION → 待人工）仅作用未被保护项。
        Map<String, String> prior = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = resource("merge-expected.json")
                .path("scenarioB").path("prior").fields();
        while (it.hasNext())
        {
            Map.Entry<String, JsonNode> e = it.next();
            prior.put(e.getKey(), e.getValue().asText());
        }
        CmpAiFillMerge.Outcome withPrior = CmpAiFillMerge.merge(
                decisions, prior, occupiedBlocksOf(resource("merge-expected.json")
                        .path("scenarioB").path("priorOccupancy"), blockMap),
                blockMap, allProps, known);
        assertEquals(1, withPrior.counts.get(CmpAiFillMerge.STATE_SAVED).intValue());
        assertEquals(1, withPrior.counts.get(CmpAiFillMerge.STATE_MANUAL_DRAFT).intValue());
        assertEquals(52, withPrior.counts.get(CmpAiFillMerge.STATE_MANUAL_REQUIRED).intValue());
    }
}
