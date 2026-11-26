package com.ruoyi.cmp.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * TASK-CMP-AI-FILL-05：AI 决策 → 正式条目最终状态的**参考归并器**（T1 规格）。
 *
 * 规格单一定义点：与 T1 交付的 Python 参考实现 {@code sample/merge_ref.py} 逐行同规格，
 * 由 {@code CmpAiFillMergeTest} 对 T1 归档 {@code merge-expected.json} 八场景做逐项对照——
 * 两个实现必须对同一输入复现相同输出，T3 验收以此为准。
 *
 * 归并规则（r4–r7 复核定稿）：
 * <ol>
 * <li>预检剔除（r7）：所有<b>可独立判定</b>的失格条件统一在跨条目竞争计算之前处理——
 *     目录外 propertyId（审计 UNKNOWN_PROPERTY）、重复决策（DUPLICATE_DECISION）、
 *     枚举非法（MALFORMED_DECISION）、MANUAL_REQUIRED 带来源（MALFORMED_MANUAL）、
 *     decision/reasonCode/sectionIds 组合矛盾（MALFORMED_COMBINATION，r5）、
 *     sectionIds 含未知章节（UNKNOWN_SECTION）、候选含空章节（EMPTY_SECTION，r6）、
 *     候选块属保护占用块（CONTENT_CONFLICT/PROTECTED_OCCUPIED，r7）。
 *     被剔除条目转人工并记录原因，<b>不参与块占用统计</b>——不挤占合法建议；</li>
 * <li>保护优先：已有保存（SAVED，历史待核对在此态内提示）与人工草稿（MANUAL_DRAFT）
 *     优先保留，AI 决定不作用；保护条目占用的章节经直属块映射展开为占用块集合；</li>
 * <li>竞争判定先于草稿生成且与决定顺序无关（r3/r4）：按直属 blockId 分组统计，
 *     同一直属块被 ≥2 个候选条目覆盖 → 这些条目<b>全部</b>转人工
 *     （CONTENT_CONFLICT/MULTI_CLAIM，不同章节共享同一块同样命中）；</li>
 * <li>生成：仅未被保护、无失格且竞争通过的 MATCHED 条目生成 AI 草稿（AI_FILLED）；
 *     MANUAL_REQUIRED 与未返回（NO_AI_DECISION）→ 待人工，遗漏仅作用未被保护项；</li>
 * <li>分别统计（r2）：AI 决策数、未返回数、最终各态数量是三个独立口径。</li>
 * </ol>
 *
 * @author ruoyi
 */
public final class CmpAiFillMerge
{
    /** 正式条目互斥四态（合计恒等于当前目录正式条目总数）。 */
    public static final String STATE_SAVED = "SAVED";
    public static final String STATE_MANUAL_DRAFT = "MANUAL_DRAFT";
    public static final String STATE_AI_FILLED = "AI_FILLED";
    public static final String STATE_MANUAL_REQUIRED = "MANUAL_REQUIRED";

    public static final Set<String> PROTECTED_STATES =
            new LinkedHashSet<>(java.util.Arrays.asList(STATE_SAVED, STATE_MANUAL_DRAFT));
    public static final Set<String> ALL_STATES =
            new LinkedHashSet<>(java.util.Arrays.asList(
                    STATE_SAVED, STATE_MANUAL_DRAFT, STATE_AI_FILLED, STATE_MANUAL_REQUIRED));

    /** AI 层原因码（仅三个；EMPTY_SECTION/CONTENT_CONFLICT/NO_AI_DECISION 属 CMP 查证层）。 */
    public static final Set<String> AI_REASON_CODES =
            new LinkedHashSet<>(java.util.Arrays.asList(
                    "CLEAR_TITLE_MATCH", "AMBIGUOUS_TITLE", "NO_TITLE_MATCH"));
    public static final String DECISION_MATCHED = "MATCHED";
    public static final String DECISION_MANUAL = "MANUAL_REQUIRED";

    /** 单条 AI 决策（响应里的 decisions[] 元素）。 */
    public static final class Decision
    {
        public final String propertyId;
        public final String decision;
        public final List<String> sectionIds;
        public final String reasonCode;

        public Decision(String propertyId, String decision, List<String> sectionIds, String reasonCode)
        {
            this.propertyId = propertyId;
            this.decision = decision;
            // sectionIds 保留 null：字段**缺失**与空数组语义不同（r9 P2），
            // 预检把 null 判为 MALFORMED_COMBINATION，不参与占用统计。
            this.sectionIds = sectionIds;
            this.reasonCode = reasonCode;
        }
    }

    /** 拒绝/审计明细。 */
    public static final class Rejection
    {
        public final String propertyId;
        public final String reason;
        public final String blockId;
        public final String sectionId;
        public final String detail;
        public final Set<String> relatedPropertyIds;

        public Rejection(String propertyId, String reason,
                         String blockId, String sectionId, String detail)
        {
            this(propertyId, reason, blockId, sectionId, detail, java.util.Collections.emptySet());
        }

        private Rejection(String propertyId, String reason, String blockId, String sectionId,
                          String detail, Set<String> relatedPropertyIds)
        {
            this.propertyId = propertyId;
            this.reason = reason;
            this.blockId = blockId;
            this.sectionId = sectionId;
            this.detail = detail;
            this.relatedPropertyIds = relatedPropertyIds;
        }
    }

    /** 归并结果：逐项最终状态 + 计数 + 拒绝明细。 */
    public static final class Outcome
    {
        public final Map<String, String> finalStates;
        public final Map<String, Integer> counts;
        public final List<Rejection> rejections;

        public Outcome(Map<String, String> finalStates, Map<String, Integer> counts,
                       List<Rejection> rejections)
        {
            this.finalStates = finalStates;
            this.counts = counts;
            this.rejections = rejections;
        }
    }

    private CmpAiFillMerge()
    {
    }

    /**
     * AI 决策归并到正式条目最终状态。
     *
     * @param decisions       AI 决策列表（可含重复/非法——预检剔除）
     * @param prior           {propertyId: 已有状态}，状态 ∈ {SAVED, MANUAL_DRAFT}
     * @param occupiedBlocks  已占用块集合（权威判据：当前结果 v2 值 items[].blockId，
     *                        由调用方并入人工草稿章节经直属块映射展开的块——r9）
     * @param blockMap        {sectionId: [直属 blockId,...]}——已核验解析结构；缺失或空 = 空章节
     * @param allProps        当前目录全部正式条目 ID
     * @param knownSections   本次源树全部 sectionId（非法 section 预检）
     */
    public static Outcome merge(List<Decision> decisions, Map<String, String> prior,
                                Set<String> occupiedBlocks,
                                Map<String, List<String>> blockMap,
                                List<String> allProps, Set<String> knownSections)
    {
        return merge(decisions, prior, occupiedBlocks, blockMap, allProps, knownSections, false);
    }

    public static Outcome merge(List<Decision> decisions, Map<String, String> prior,
                                Set<String> occupiedBlocks, Map<String, List<String>> blockMap,
                                List<String> allProps, Set<String> knownSections, boolean shared)
    {
        return merge(decisions, prior, occupiedBlocks, blockMap, allProps, knownSections, shared,
                java.util.Collections.<String, String>emptyMap());
    }

    /**
     * @param forcedManual 服务端确定性规则判定的"必须转人工"目标 → 原因码
     *                     （V1.1 同名规则：AI 把同名章节给了错误大类 → {@code SAME_NAME_MISMATCH}）。
     *                     该目标的 MATCHED 决定一律不进草稿，原因优先于其它预检。
     */
    public static Outcome merge(List<Decision> decisions, Map<String, String> prior,
                                Set<String> occupiedBlocks, Map<String, List<String>> blockMap,
                                List<String> allProps, Set<String> knownSections, boolean shared,
                                Map<String, String> forcedManual)
    {
        Map<String, Integer> decisionCount = new LinkedHashMap<>();
        for (Decision d : decisions)
        {
            String pid = d.propertyId;
            if (!allProps.contains(pid))
            {
                continue;                       // 目录外条目不参与任何统计
            }
            Integer n = decisionCount.get(pid);
            decisionCount.put(pid, n == null ? 1 : n + 1);
        }

        // pid -> (原因, 附加字段)；LinkedHashMap 保持写入序
        Map<String, Object[]> illegal = new LinkedHashMap<>();
        List<Rejection> audit = new ArrayList<>();
        List<Decision> validMatched = new ArrayList<>();
        Set<String> protectedEntries = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : prior.entrySet())
        {
            if (PROTECTED_STATES.contains(e.getValue()))
            {
                protectedEntries.add(e.getKey());
            }
        }

        for (Decision d : decisions)
        {
            String pid = d.propertyId;
            if (!allProps.contains(pid))
            {
                audit.add(new Rejection(pid, "UNKNOWN_PROPERTY", null, null, null));
                continue;
            }
            String forcedReason = forcedManual.get(pid);
            if (forcedReason != null && DECISION_MATCHED.equals(d.decision))
            {
                // 服务端同名规则优先：即使 AI 给了 MATCHED，也按明确原因转人工
                illegal.put(pid, pair(forcedReason, null, null, "SAME_NAME_MISMATCH"));
                continue;
            }
            if (decisionCount.get(pid) > 1)
            {
                illegal.put(pid, pair("DUPLICATE_DECISION", null, null, null));
                continue;                       // 重复条目的全部决策都不进占用
            }
            if (!DECISION_MATCHED.equals(d.decision) && !DECISION_MANUAL.equals(d.decision))
            {
                illegal.put(pid, pair("MALFORMED_DECISION", null, null, null));
                continue;
            }
            if (d.sectionIds == null)
            {
                // r9 P2：sectionIds 字段缺失是必填缺失，非「合法空来源」——CMP 层拒绝该条
                illegal.put(pid, pair("MALFORMED_COMBINATION", null, null, null));
                continue;
            }
            if (DECISION_MANUAL.equals(d.decision) && !d.sectionIds.isEmpty())
            {
                illegal.put(pid, pair("MALFORMED_MANUAL", null, null, null));
                continue;
            }
            // 组合约束（r5）
            if (DECISION_MATCHED.equals(d.decision)
                    && (d.sectionIds.isEmpty() || !"CLEAR_TITLE_MATCH".equals(d.reasonCode)))
            {
                illegal.put(pid, pair("MALFORMED_COMBINATION", null, null, null));
                continue;
            }
            if (DECISION_MANUAL.equals(d.decision)
                    && !("AMBIGUOUS_TITLE".equals(d.reasonCode) || "NO_TITLE_MATCH".equals(d.reasonCode)))
            {
                illegal.put(pid, pair("MALFORMED_COMBINATION", null, null, null));
                continue;
            }
            boolean unknownSection = false;
            for (String s : d.sectionIds)
            {
                if (!knownSections.contains(s))
                {
                    unknownSection = true;
                    break;
                }
            }
            if (unknownSection)
            {
                illegal.put(pid, pair("UNKNOWN_SECTION", null, null, null));
                continue;
            }
            if (protectedEntries.contains(pid))
            {
                continue;                       // 保护条目：AI 决定不作用，不进占用
            }
            if (DECISION_MATCHED.equals(d.decision))
            {
                // r6：候选任一章节无直属块 → 整条候选作废，块不参与竞争
                String emptySection = null;
                for (String s : d.sectionIds)
                {
                    List<String> blocks = blockMap.get(s);
                    if (blocks == null || blocks.isEmpty())
                    {
                        emptySection = s;
                        break;
                    }
                }
                if (emptySection != null)
                {
                    illegal.put(pid, pair("EMPTY_SECTION", emptySection, null, null));
                    continue;
                }
                // r7：候选块属保护占用 → 独立判定失格，不进分组竞争
                Set<String> candidateBlocks = candidateBlocks(d, blockMap);
                String occupiedBlock = null;
                for (String b : candidateBlocks)
                {
                    if (!shared && occupiedBlocks.contains(b))
                    {
                        occupiedBlock = b;
                        break;
                    }
                }
                if (occupiedBlock != null)
                {
                    illegal.put(pid, pair("CONTENT_CONFLICT", occupiedBlock, null, "PROTECTED_OCCUPIED"));
                    continue;
                }
                validMatched.add(d);
            }
        }

        // 第一遍（顺序无关）：按直属块分组统计候选覆盖
        Map<String, List<String>> claimByBlock = new LinkedHashMap<>();
        for (Decision d : validMatched)
        {
            for (String b : candidateBlocks(d, blockMap))
            {
                List<String> claimants = claimByBlock.get(b);
                if (claimants == null)
                {
                    claimants = new ArrayList<>();
                    claimByBlock.put(b, claimants);
                }
                claimants.add(d.propertyId);
            }
        }

        // 第二遍：逐条目归类
        Map<String, String> finalStates = new LinkedHashMap<>();
        List<Rejection> rejections = new ArrayList<>(audit);
        for (String pid : allProps)
        {
            if (protectedEntries.contains(pid))
            {
                finalStates.put(pid, prior.get(pid));   // 保护优先，AI 决定不作用
                continue;
            }
            Object[] bad = illegal.get(pid);
            if (bad != null)
            {
                finalStates.put(pid, STATE_MANUAL_REQUIRED);
                rejections.add(new Rejection(pid, (String) bad[0],
                        (String) bad[1], (String) bad[2], (String) bad[3]));
                continue;
            }
            Integer n = decisionCount.get(pid);
            if (n == null)
            {
                finalStates.put(pid, STATE_MANUAL_REQUIRED);    // 遗漏仅作用未被保护项
                continue;
            }
            Decision d = findDecision(decisions, pid);
            if (DECISION_MANUAL.equals(d.decision))
            {
                finalStates.put(pid, STATE_MANUAL_REQUIRED);
                continue;
            }
            // MATCHED 且预检全部通过：按直属块查证跨条目竞争
            String sharedBlock = null;
            Set<String> competingProperties = new LinkedHashSet<>();
            for (String b : candidateBlocks(d, blockMap))
            {
                List<String> claimants = claimByBlock.get(b);
                if (claimants != null && claimants.size() >= 2)
                {
                    if (sharedBlock == null)
                    {
                        sharedBlock = b;
                    }
                    competingProperties.addAll(claimants);
                }
            }
            if (!shared && sharedBlock != null)
            {
                finalStates.put(pid, STATE_MANUAL_REQUIRED);
                competingProperties.remove(pid);
                rejections.add(new Rejection(pid, "CONTENT_CONFLICT",
                        sharedBlock, null, "MULTI_CLAIM", competingProperties));
                continue;
            }
            finalStates.put(pid, STATE_AI_FILLED);
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String st : ALL_STATES)
        {
            int c = 0;
            for (String v : finalStates.values())
            {
                if (st.equals(v))
                {
                    c++;
                }
            }
            counts.put(st, c);
        }
        counts.put("aiDecisions", decisions.size());
        Set<String> decidedPids = new LinkedHashSet<>();
        for (Decision d : decisions)
        {
            decidedPids.add(d.propertyId);
        }
        int omitted = 0;
        for (String p : allProps)
        {
            if (!prior.containsKey(p) && !decidedPids.contains(p))
            {
                omitted++;
            }
        }
        counts.put("omittedNoDecision", omitted);
        counts.put("illegalDecisions", audit.size() + illegal.size());
        return new Outcome(finalStates, counts, rejections);
    }

    private static Decision findDecision(List<Decision> decisions, String pid)
    {
        for (Decision d : decisions)
        {
            if (pid.equals(d.propertyId))
            {
                return d;
            }
        }
        throw new IllegalStateException("决策缺失：" + pid);
    }

    private static Set<String> candidateBlocks(Decision d, Map<String, List<String>> blockMap)
    {
        Set<String> blocks = new LinkedHashSet<>();
        for (String s : d.sectionIds)
        {
            List<String> b = blockMap.get(s);
            if (b != null)
            {
                blocks.addAll(b);
            }
        }
        return blocks;
    }

    private static Object[] pair(String reason, String blockId, String sectionId, String detail)
    {
        return new Object[] {reason, blockId, sectionId, detail};
    }
}
