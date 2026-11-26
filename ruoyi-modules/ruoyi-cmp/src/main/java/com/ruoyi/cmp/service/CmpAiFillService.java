package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.ai.CmpAiClient;
import com.ruoyi.cmp.ai.CmpAiException;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.AiFillEntry;
import com.ruoyi.cmp.dto.AiFillPreviewRequest;
import com.ruoyi.cmp.dto.AiFillPreviewResponse;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * TASK-CMP-AI-FILL-05：AI 填充预览服务（T2 两棵树 + AI 客户端；T3 校验归并）。
 *
 * 职责与边界：
 * <ul>
 * <li>两棵树由<b>权威数据</b>构建：源树来自已核验解析结构（sections，白名单字段
 *     sectionId/number/title/children），目标树来自正式目录唯一源
 *     {@link CmpRequirementCatalog}（分组 + 叶节点 propertyId/title）；</li>
 * <li>AI 输入只含标题、显示编号、父子结构与稳定 ID——无正文、无表格、无资产地址、
 *     无用户身份、无凭据（AF06 数据边界）；</li>
 * <li>AI 未配置（cmp.ai.base-url 为空）或调用失败时整次失败（AI_FILL_*），
 *     人工填充入口不受影响；</li>
 * <li>归并采用参考规格 {@link CmpAiFillMerge}（T1 merge_ref 同规格，逐场景对照测试）；
 *     保护优先：已有正式保存（v2 且同结果身份）与请求携带的人工草稿不被 AI 覆盖；</li>
 * <li>响应包含目录全部正式条目（每项恰一互斥四态），汇总与条目一一对应。</li>
 * </ul>
 *
 * 日志只含文档标识、计数与错误码；标题原文与 AI 响应内容不落日志（AF06）。
 *
 * @author ruoyi
 */
@Service
public class CmpAiFillService
{
    private static final Logger log = LoggerFactory.getLogger(CmpAiFillService.class);

    public static final String AI_FILL = "AI_FILL";
    private static final int WIRE_SCHEMA_VERSION = 1;

    private final CmpResultService resultService;
    private final CmpRequirementCatalog catalog;
    private final CmpAiClient aiClient;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpRequirementUsageService usageService;
    private final CmpProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public CmpAiFillService(CmpResultService resultService, CmpRequirementCatalog catalog,
                            CmpAiClient aiClient, CmpPropertyValueMapper propertyValueMapper,
                            CmpRequirementUsageService usageService, CmpProperties props)
    {
        this.resultService = resultService;
        this.catalog = catalog;
        this.aiClient = aiClient;
        this.propertyValueMapper = propertyValueMapper;
        this.usageService = usageService;
        this.props = props;
    }

    /**
     * AI 填充预览：构建两棵树 → 调用 AI → 校验归并 → 返回逐条目决定与汇总。
     */
    public AiFillPreviewResponse preview(String documentId, AiFillPreviewRequest request)
            throws CmpException
    {
        if (request == null || request.getCatalogVersion() == null
                || request.getCatalogVersion().trim().isEmpty())
        {
            throw CmpException.badRequest("INVALID_REQUEST", "catalogVersion 必填");
        }
        if (!CmpRequirementCatalog.CATALOG_VERSION.equals(request.getCatalogVersion()))
        {
            throw CmpException.conflict(AI_FILL,
                    "目录版本不匹配：请求 " + request.getCatalogVersion()
                            + "，服务端 " + CmpRequirementCatalog.CATALOG_VERSION);
        }
        // V1.1 §4.2：AI 候选目标与配对输出**仅包含 9 个 A. 大类**。
        // 旧逐条入口（按小类生成草稿）已停止——旧客户端不带 sourceCoverage 时明确拒绝，
        // 避免服务端仍按 54 个小类产出草稿。
        if (!request.isSourceCoverage())
        {
            throw CmpException.conflict("AI_FILL_WORKBENCH_ONLY",
                    "AI 填充已收敛为按大类配对，请使用填充工作台入口（sourceCoverage=true）；"
                            + "旧逐条入口只提供归类说明与历史回查");
        }
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        ResultIdentity identity = identityOf(verified);
        requireSameIdentity(request.getResultIdentity(), identity);

        JsonNode structure = verified.getStructure();
        List<JsonNode> sections = new ArrayList<>();
        for (JsonNode s : structure.path("sections"))
        {
            sections.add(s);
        }

        // ---- T2：两棵树（权威数据、白名单字段）----
        ArrayNode sourceTree = buildSourceTree(sections);
        // V1.1：目标树只有 9 个大类可作候选（propertyId=groupId, targetKind=GROUP）；
        // 54 个小类仅作为分组的子节点说明（不带 propertyId，不能作为候选目标）。
        ArrayNode formalTree = buildFormalTree();

        // 源树结构与块映射（供归并；knownSections 从已核验结构取）
        // r13：块映射只保留**实块**——与正式取值口径（B1 预览装配 items 数）一致，
        // sections[].directBlockIds 里指向不存在块实体的引用不计为可取内容，
        // 否则无实块的章节会被误判为可填充。
        Set<String> existingBlocks = new LinkedHashSet<>();
        for (JsonNode b : structure.path("blocks"))
        {
            String bid = b.path("blockId").asText(null);
            if (bid != null && !bid.isEmpty())
            {
                existingBlocks.add(bid);
            }
        }
        Set<String> knownSections = new LinkedHashSet<>();
        Map<String, List<String>> blockMap = new LinkedHashMap<>();
        Map<String, JsonNode> sectionById = new LinkedHashMap<>();
        for (JsonNode s : sections)
        {
            String sid = s.path("sectionId").asText(null);
            if (sid == null || !knownSections.add(sid))
            {
                throw CmpException.conflict(AI_FILL, "解析结构 sectionId 缺失或重复");
            }
            sectionById.put(sid, s);
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : s.path("directBlockIds"))
            {
                String bid = b.asText();
                if (existingBlocks.contains(bid))
                {
                    blocks.add(bid);       // 只收实块
                }
            }
            blockMap.put(sid, blocks);
        }

        // ---- 调用 AI（未配置/失败 = 整次失败，保留人工入口）----
        String requestId = "af-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        // r9：保护态（任意结果身份的 v2 正式值 + 人工草稿）与权威块占用分别判定；
        // 占用不可核验在发包前整次失败（不可核验不自动填充）。
        Map<String, String> prior = new LinkedHashMap<>();
        collectProtectionAndOccupancy(documentId, identity,
                request, prior, blockMap, knownSections);

        ObjectNode wire = mapper.createObjectNode();
        wire.put("schemaVersion", WIRE_SCHEMA_VERSION);
        wire.put("requestId", requestId);
        wire.set("sourceTree", sourceTree);
        wire.set("formalTree", formalTree);
        // V1.1 §4.2：候选目标只有 9 个大类。小类只作为大类的归类说明出现在 children；
        // 内容符合小类说明时也必须输出该小类所属**大类**的 propertyId。
        wire.put("matchingPolicy", "按原文覆盖配对，候选目标只有 9 个 A. 大类（带 propertyId 的节点）。"
                + "大类名称与章节标题明确同名时直接归入该类；内容符合某个小类说明时，"
                + "输出该小类所属大类的 propertyId；无法确定归属时留待人工。"
                + "同一原文可关联多个大类（合法共享），允许目录留空。"
                + "仅返回 schemaVersion、requestId、decisions，禁止解释文字。");
        requireOutboundLimits(wire);
        ObjectNode aiResponse;
        try
        {
            aiResponse = aiClient.call(wire);
        }
        catch (CmpAiException e)
        {
            log.info("CMP AI 填充调用失败 document={} code={}", documentId, e.getErrorCode());
            throw CmpException.conflict(e.getErrorCode(),
                    "AI 填充本次未生成：" + e.getMessage() + "（可重试或继续人工）");
        }
        // r9 P1：AI 返回后、归并前复查权威结果身份——期间解析任务切换或结果
        // 不可用即整次失败，绝不带着旧身份返回草稿（迟到响应不得写入新任务）。
        ResultIdentity reVerified;
        try
        {
            reVerified = identityOf(resultService.requireVerified(documentId));
        }
        catch (CmpException e)
        {
            log.info("CMP AI 填充结果复查不可用 document={} reason={}", documentId, e.getErrorCode());
            throw CmpException.conflict(AI_FILL,
                    "AI 填充期间解析结果已变化或不可用，本次未生成（请刷新后重试）");
        }
        if (!identityOfEquals(reVerified, identity))
        {
            log.info("CMP AI 填充结果切换 document={} old={} new={}",
                    documentId, identity.getCmpJobId(), reVerified.getCmpJobId());
            throw CmpException.conflict(AI_FILL,
                    "AI 填充期间解析结果已切换，本次未生成（请刷新后重试）");
        }
        // r10 P1：AI 等待期间可能有新保存与新占用——按当前身份**重新**读取权威
        // 保护态与占用，以第二次读取为准归并（发包前的第一次仅承担不可核验早失败）。
        prior = new LinkedHashMap<>();
        Map<String, Set<String>> occupiedByBlock = collectProtectionAndOccupancy(documentId, reVerified,
                request, prior, blockMap, knownSections);
        requireWholeResponse(aiResponse, requestId);

        // ---- 响应解析为决策列表（整体结构不符 = 整次失败）----
        List<CmpAiFillMerge.Decision> decisions = new ArrayList<>();
        JsonNode decisionsNode = aiResponse.path("decisions");
        if (!decisionsNode.isArray())
        {
            throw CmpException.conflict(AI_FILL, "AI 填充响应 decisions 缺失或非数组");
        }
        for (JsonNode d : decisionsNode)
        {
            if (!d.isObject())
            {
                throw CmpException.conflict(AI_FILL, "AI 填充响应 decisions 元素须为对象");
            }
            // r9 P2：sectionIds 必填——字段缺失或非数组保留 null 标记（≠ 空数组），
            // 由归并器预检判 MALFORMED_COMBINATION；成员非字符串同样视为缺失。
            List<String> sectionIds = null;
            JsonNode secs = d.path("sectionIds");
            if (secs.isArray())
            {
                List<String> parsed = new ArrayList<>();
                boolean allStrings = true;
                for (JsonNode x : secs)
                {
                    if (!x.isTextual())
                    {
                        allStrings = false;
                        break;
                    }
                    parsed.add(x.asText());
                }
                if (allStrings)
                {
                    sectionIds = parsed;    // 空数组合法（≠ 字段缺失）
                }
            }
            decisions.add(new CmpAiFillMerge.Decision(
                    d.path("propertyId").asText(null),
                    d.path("decision").asText(null),
                    sectionIds,
                    d.path("reasonCode").asText(null)));
        }

        // V1.1 §4.2 / AC06：**同名大类必须直接归入**，不能只写在提示词里。
        // 服务端按"章节标题 == 大类名称（规范化后）"做确定性校验：
        //   - 同名命中的大类强制生成 MATCHED 草稿（即使 AI 没给或给了 MANUAL）；
        //   - AI 把该章节给了别的大类 → 该条按 SAME_NAME_MISMATCH 转人工，绝不落草稿。
        SameNameAdjustment sameName = applySameNameRule(sections, decisions);
        decisions = sameName.decisions;

        // AC06 第二层：**子树展开也必须遵守同名归类**。
        // AI 选中的父章节会展开到后代；若后代里有“同名归入其它大类”的章节，
        // 必须从错误大类的来源中剔除（含其后代），否则展开会绕过同名规则。
        // 剔除后的来源改成“明确章节列表 + includeDescendants=false”，
        // 这样后续保存不会再把被剔除的后代重新展开回来。
        Map<String, List<String>> children = new LinkedHashMap<>();
        for (JsonNode section : sections)
        {
            String parent = section.path("parentId").asText(null);
            children.computeIfAbsent(parent == null ? "" : parent, k -> new ArrayList<>())
                    .add(section.path("sectionId").asText());
        }
        List<CmpAiFillMerge.Decision> prunedDecisions = new ArrayList<>();
        Map<String, List<String>> aiBlockMap = new LinkedHashMap<>();
        Set<String> prunedTargets = new LinkedHashSet<>(sameName.prunedTargets);
        for (CmpAiFillMerge.Decision d : decisions)
        {
            if (!CmpAiFillMerge.DECISION_MATCHED.equals(d.decision) || d.sectionIds == null)
            {
                prunedDecisions.add(d);
                continue;
            }
            PrunedDecision pruned = pruneDecisionSources(d.propertyId, d.sectionIds,
                    sectionById, children, blockMap, sameName.hitGroupBySection);
            if (pruned.skipped)
            {
                prunedTargets.add(d.propertyId);
            }
            if (pruned.sectionIds.isEmpty() && pruned.skipped)
            {
                // 父章节的全部内容都属于别的大类 → 明确转人工
                sameName.forcedManual.put(d.propertyId, "SAME_NAME_MISMATCH");
            }
            prunedDecisions.add(new CmpAiFillMerge.Decision(
                    d.propertyId, d.decision, pruned.sectionIds, d.reasonCode));
            for (String sid : pruned.sectionIds)
            {
                List<String> blocks = pruned.skipped
                        ? blockMap.getOrDefault(sid, java.util.Collections.<String>emptyList())
                        : subtreeBlocks(sid, children, blockMap);
                aiBlockMap.putIfAbsent(sid, blocks);
            }
        }
        decisions = prunedDecisions;

        // ---- 保护态与占用（r7：独立失格统一在竞争前）----
        // V1.1：候选集合 = 9 个大类；AI 输出小类/未知 ID 一律被归并器判未知而拒绝。
        List<String> allProps = new ArrayList<>();
        for (JsonNode item : catalog.fillTargets())
        {
            allProps.add(item.path("propertyId").asText());
        }
        CmpAiFillMerge.Outcome outcome = CmpAiFillMerge.merge(
                decisions, prior, occupiedByBlock.keySet(), aiBlockMap, allProps, knownSections,
                true, sameName.forcedManual);

        // ---- 响应组装 ----
        AiFillPreviewResponse response = new AiFillPreviewResponse();
        response.setRequestId(requestId);
        response.setCatalogVersion(CmpRequirementCatalog.CATALOG_VERSION);
        response.setResultIdentity(identity);
        response.setEntries(buildEntries(outcome, prior, request.getManualDrafts(),
            sectionById, catalog, decisions, occupiedByBlock,
            sameName.forcedTargets, prunedTargets));
        response.setSummary(outcome.counts);
        response.setRejections(toRejectionMaps(outcome.rejections));
        response.setSourceTree(sourceTree);
        response.setFormalTree(formalTree);
        log.info("CMP AI 填充预览完成 document={} entries={} aiDecisions={}",
                documentId, outcome.finalStates.size(), decisions.size());
        return response;
    }

    /**
     * 同名大类的服务端确定性校验（V1.1 §4.2 / AC06）。
     *
     * <p>规则：原文章节标题与某个大类名称**明确同名**时，直接归入该大类。
     * 比较前做规范化（去掉编号、空格、标点，字母统一小写），避免“A.8 次级供应商构型管理”
     * 与“A.8次级供应商构型管理”“次级供应商构型管理”这类展示差异造成漏判。</p>
     *
     * <p>输出三类调整：</p>
     * <ol>
     *   <li>{@code forcedTargets}：命中同名的大类 → 强制 MATCHED（AI 未给/给 MANUAL 也覆盖）；</li>
     *   <li>{@code forcedManual}：AI 把同名章节给了其它大类 → 该大类按
     *       {@code SAME_NAME_MISMATCH} 转人工（不生成错误草稿）；</li>
     *   <li>同一条决定里与同名命中的章节会被移出（其余章节保留）。</li>
     * </ol>
     *
     * <p>不做猜测：规范化后同名的大类不唯一（歧义）或章节标题为空时不强制，仍按 AI/人工处理。</p>
     */
    private SameNameAdjustment applySameNameRule(List<JsonNode> sections,
                                                 List<CmpAiFillMerge.Decision> decisions)
    {
        Map<String, String> groupByNormalizedLabel = new LinkedHashMap<>();
        Set<String> ambiguousLabels = new LinkedHashSet<>();
        for (JsonNode group : catalog.groups())
        {
            String normalized = normalizeSameName(group.path("labelZh").asText(""));
            if (normalized.isEmpty())
            {
                continue;
            }
            String previous = groupByNormalizedLabel.put(normalized, group.path("groupId").asText());
            if (previous != null)
            {
                ambiguousLabels.add(normalized);      // 两个大类同名：不强制，免得猜错
            }
        }
        for (String ambiguous : ambiguousLabels)
        {
            groupByNormalizedLabel.remove(ambiguous);
        }

        // sectionId → 命中大类（仅“明确同名”）
        Map<String, String> hitGroupBySection = new LinkedHashMap<>();
        for (JsonNode section : sections)
        {
            String sectionId = section.path("sectionId").asText(null);
            String normalized = normalizeSameName(section.path("title").asText(""));
            if (sectionId == null || sectionId.isEmpty() || normalized.isEmpty())
            {
                continue;
            }
            String groupId = groupByNormalizedLabel.get(normalized);
            if (groupId != null)
            {
                hitGroupBySection.put(sectionId, groupId);
            }
        }
        if (hitGroupBySection.isEmpty())
        {
            return new SameNameAdjustment(decisions, new LinkedHashSet<String>(),
                    new LinkedHashMap<String, String>(), hitGroupBySection);
        }

        // 同一大类是否被 AI 重复决定：重复属于畸形输出，交由归并器判 DUPLICATE，不强制
        Map<String, Integer> decisionCount = new LinkedHashMap<>();
        for (CmpAiFillMerge.Decision d : decisions)
        {
            String pid = d.propertyId;
            Integer n = decisionCount.get(pid);
            decisionCount.put(pid, n == null ? 1 : n + 1);
        }

        Map<String, LinkedHashSet<String>> forcedSectionsByGroup = new LinkedHashMap<>();
        for (Map.Entry<String, String> hit : hitGroupBySection.entrySet())
        {
            String groupId = hit.getValue();
            if (decisionCount.getOrDefault(groupId, 0) > 1)
            {
                continue;       // 重复决定：不覆盖畸形输入
            }
            forcedSectionsByGroup.computeIfAbsent(groupId, k -> new LinkedHashSet<>())
                    .add(hit.getKey());
        }

        List<CmpAiFillMerge.Decision> adjusted = new ArrayList<>();
        Map<String, String> forcedManual = new LinkedHashMap<>();
        for (CmpAiFillMerge.Decision d : decisions)
        {
            String pid = d.propertyId;
            boolean matched = CmpAiFillMerge.DECISION_MATCHED.equals(d.decision);
            List<String> kept = new ArrayList<>();
            if (matched && d.sectionIds != null)
            {
                for (String sid : d.sectionIds)
                {
                    String hitGroup = hitGroupBySection.get(sid);
                    if (hitGroup == null || hitGroup.equals(pid))
                    {
                        kept.add(sid);      // 未被同名规则命中，或本来就归给正确大类
                    }
                }
            }
            LinkedHashSet<String> forced = forcedSectionsByGroup.get(pid);
            if (forced != null)
            {
                // 同名命中优先：AI 给 MANUAL_REQUIRED 也要覆盖为 MATCHED（“直接归入”）
                for (String sid : forced)
                {
                    if (!kept.contains(sid))
                    {
                        kept.add(sid);
                    }
                }
                adjusted.add(new CmpAiFillMerge.Decision(
                        pid, CmpAiFillMerge.DECISION_MATCHED, kept, "CLEAR_TITLE_MATCH"));
                continue;
            }
            if (matched && d.sectionIds != null && kept.isEmpty() && !d.sectionIds.isEmpty())
            {
                // AI 把（全部）同名章节给了错误大类 → 明确定性为同名冲突，转人工
                forcedManual.put(pid, "SAME_NAME_MISMATCH");
                adjusted.add(new CmpAiFillMerge.Decision(pid, d.decision, kept, d.reasonCode));
                continue;
            }
            adjusted.add(matched && d.sectionIds != null
                    ? new CmpAiFillMerge.Decision(pid, d.decision, kept, d.reasonCode)
                    : d);
        }

        // AI 完全没给命中大类任何决定 → 补一条 MATCHED，确保“直接归入”
        Set<String> present = new LinkedHashSet<>();
        for (CmpAiFillMerge.Decision d : adjusted)
        {
            present.add(d.propertyId);
        }
        for (Map.Entry<String, LinkedHashSet<String>> e : forcedSectionsByGroup.entrySet())
        {
            if (!present.contains(e.getKey()))
            {
                adjusted.add(new CmpAiFillMerge.Decision(
                        e.getKey(), CmpAiFillMerge.DECISION_MATCHED,
                        new ArrayList<>(e.getValue()), "CLEAR_TITLE_MATCH"));
            }
        }

        return new SameNameAdjustment(adjusted,
                new LinkedHashSet<>(forcedSectionsByGroup.keySet()), forcedManual,
                hitGroupBySection);
    }

    /**
     * 同名比较的规范化：去掉编号前缀、空白与所有标点/符号，字母小写。
     * 例：{@code "A.8 次级供应商构型管理"} / {@code "A.8次级供应商构型管理"} /
     * {@code "次级供应商构型管理"} → {@code "次级供应商构型管理"}。
     */
    static String normalizeSameName(String raw)
    {
        if (raw == null)
        {
            return "";
        }
        String compact = raw.replaceAll("[^\\p{L}\\p{N}]+", "");
        // 去掉开头的编号：8 / A8 / A.8 / 8.1 / 附录A8
        compact = compact.replaceAll("^(?:附录)?(?:[A-Za-z])?[0-9]+", "");
        return compact.toLowerCase(java.util.Locale.ROOT);
    }

    /** 同名规则调整结果。 */
    private static final class SameNameAdjustment
    {
        final List<CmpAiFillMerge.Decision> decisions;
        /** 被同名规则命中并强制生成草稿的大类。 */
        final Set<String> forcedTargets;
        /** AI 误归给其它大类的目标 → 明确原因（SAME_NAME_MISMATCH）。 */
        final Map<String, String> forcedManual;
        /** sectionId → 同名命中的大类（含后代章节；用于子树展开时剔除）。 */
        final Map<String, String> hitGroupBySection;
        /** 因同名章节被从来源中剔除（需要 includeDescendants=false 保存）的大类。 */
        final Set<String> prunedTargets = new LinkedHashSet<>();

        SameNameAdjustment(List<CmpAiFillMerge.Decision> decisions, Set<String> forcedTargets,
                           Map<String, String> forcedManual,
                           Map<String, String> hitGroupBySection)
        {
            this.decisions = decisions;
            this.forcedTargets = forcedTargets;
            this.forcedManual = forcedManual;
            this.hitGroupBySection = hitGroupBySection;
        }
    }

    /** 子树展开时按同名规则裁剪后的来源。 */
    private static final class PrunedDecision
    {
        final List<String> sectionIds;
        /** 是否因同名命中剔除了某些后代（true 时保存必须 includeDescendants=false）。 */
        final boolean skipped;

        PrunedDecision(List<String> sectionIds, boolean skipped)
        {
            this.sectionIds = sectionIds;
            this.skipped = skipped;
        }
    }

    /**
     * 按同名规则裁剪一个 AI 决定的来源子树。
     *
     * <p>遍历 AI 选中的每个根及其后代：遇到“同名归入其它大类”的章节时，
     * 连同其整棵子树一起跳过；其余有实块的章节按先序保留。
     * 这样后续保存（sectionIds + includeDescendants=false）不会把被剔除的后代重新展开回来。</p>
     *
     * <p>未知章节原样保留（交给归并器报 UNKNOWN_SECTION）；整棵子树确实没有实块时保留根，
     * 交给归并器报 EMPTY_SECTION，而不是悄悄变成空来源。</p>
     */
    private static PrunedDecision pruneDecisionSources(
            String targetGroup, List<String> roots, Map<String, JsonNode> sectionById,
            Map<String, List<String>> children, Map<String, List<String>> directBlocks,
            Map<String, String> hitGroupBySection)
    {
        LinkedHashSet<String> kept = new LinkedHashSet<>();
        boolean anySkipped = false;
        for (String root : roots)
        {
            if (!sectionById.containsKey(root))
            {
                kept.add(root);         // 未知章节：保留给归并器判 UNKNOWN_SECTION
                continue;
            }
            boolean skippedInRoot = false;
            boolean blocksInRoot = false;
            Set<String> visited = new LinkedHashSet<>();
            Deque<String> pending = new ArrayDeque<>();
            pending.add(root);
            while (!pending.isEmpty())
            {
                String id = pending.removeFirst();
                if (!visited.add(id))
                {
                    continue;
                }
                String hitGroup = hitGroupBySection.get(id);
                if (hitGroup != null && !hitGroup.equals(targetGroup))
                {
                    // 同名归入其它大类：整棵子树都不属于本目标
                    skippedInRoot = true;
                    anySkipped = true;
                    continue;
                }
                if (!directBlocks.getOrDefault(id, java.util.Collections.<String>emptyList()).isEmpty())
                {
                    kept.add(id);
                    blocksInRoot = true;
                }
                pending.addAll(children.getOrDefault(id, java.util.Collections.<String>emptyList()));
            }
            if (!blocksInRoot && !skippedInRoot)
            {
                kept.add(root);         // 空章节：保留根，归并器报 EMPTY_SECTION
            }
        }
        return new PrunedDecision(new ArrayList<>(kept), anySkipped);
    }

    /** 子树块并集（未裁剪的根沿用此前的“父章节含后代内容”语义）。 */
    private static List<String> subtreeBlocks(String root, Map<String, List<String>> children,
                                              Map<String, List<String>> directBlocks)
    {
        LinkedHashSet<String> blocks = new LinkedHashSet<>();
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty())
        {
            String id = pending.removeFirst();
            if (!visited.add(id))
            {
                continue;
            }
            blocks.addAll(directBlocks.getOrDefault(id, java.util.Collections.<String>emptyList()));
            pending.addAll(children.getOrDefault(id, java.util.Collections.<String>emptyList()));
        }
        return new ArrayList<>(blocks);
    }

    private ResultIdentity identityOf(CmpResultService.VerifiedResult verified)
    {
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(verified.getJob().getResultRefJobId());
        identity.setAttemptNo(verified.getJob().getResultRefAttemptNo());
        identity.setManifestSha256(verified.getJob().getResultManifestSha256());
        identity.setCmpJobId(verified.getJob().getCmpJobId());
        return identity;
    }

    /** 结果身份漂移拒绝：请求携带的身份必须与权威核验结果全等（防旧响应写入新任务）。 */
    private void requireSameIdentity(ResultIdentity requested, ResultIdentity authoritative)
            throws CmpException
    {
        if (requested == null)
        {
            return;     // 未携带 = 按当前权威处理（首次进入场景）
        }
        boolean same = java.util.Objects.equals(requested.getJobId(), authoritative.getJobId())
                && java.util.Objects.equals(requested.getAttemptNo(), authoritative.getAttemptNo())
                && java.util.Objects.equals(requested.getManifestSha256(), authoritative.getManifestSha256());
        if (!same)
        {
            throw CmpException.conflict(AI_FILL,
                    "结果身份与当前核验结果不一致（页面可能停留在旧版本），请刷新后重试");
        }
    }

    /** 整次失败判定：schemaVersion、requestId、decisions 结构（保留已有草稿）。 */
    private void requireWholeResponse(ObjectNode aiResponse, String requestId) throws CmpException
    {
        JsonNode version = aiResponse.path("schemaVersion");
        if (!version.isInt() || version.asInt() != WIRE_SCHEMA_VERSION)
        {
            throw CmpException.conflict(AI_FILL, "AI 填充响应 schemaVersion 不符");
        }
        String respId = aiResponse.path("requestId").asText(null);
        if (respId == null || respId.trim().isEmpty() || !respId.equals(requestId))
        {
            throw CmpException.conflict(AI_FILL, "AI 填充响应 requestId 与请求不一致");
        }
    }

    private static boolean identityOfEquals(ResultIdentity a, ResultIdentity b)
    {
        return java.util.Objects.equals(a.getJobId(), b.getJobId())
                && java.util.Objects.equals(a.getAttemptNo(), b.getAttemptNo())
                && java.util.Objects.equals(a.getManifestSha256(), b.getManifestSha256());
    }

    /**
     * 出站上限（r9 P2）：请求体 UTF-8 字节数与节点数在发包前拒绝——
     * 超限零请求，人工入口不受影响。
     */
    private void requireOutboundLimits(ObjectNode wire) throws CmpException
    {
        CmpProperties.Ai ai = props.getAi();
        int nodeCount = countNodes(wire.path("sourceTree")) + countNodes(wire.path("formalTree"));
        if (nodeCount > ai.getMaxNodes())
        {
            throw CmpException.conflict(AI_FILL,
                    "标题树节点数超过上限 " + ai.getMaxNodes() + "，AI 填充未发送（请继续人工）");
        }
        int bytes = wire.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > ai.getMaxRequestBytes())
        {
            throw CmpException.conflict(AI_FILL,
                    "AI 请求体超过上限 " + ai.getMaxRequestBytes() + "B，AI 填充未发送（请继续人工）");
        }
    }

    private static int countNodes(JsonNode tree)
    {
        int n = 0;
        for (JsonNode node : tree)
        {
            n++;
            n += countNodes(node.path("children"));
        }
        return n;
    }

    /**
     * 源树：白名单字段，按解析 order 保持源顺序，父子由 parentId 还原。
     * 目录页排除沿用解析结果（structure.sections 已排除）。
     */
    private ArrayNode buildSourceTree(List<JsonNode> sections)
    {
        Map<String, ObjectNode> nodes = new LinkedHashMap<>();
        List<JsonNode> ordered = new ArrayList<>(sections);
        ordered.sort((a, b) -> Integer.compare(a.path("order").asInt(), b.path("order").asInt()));
        for (JsonNode s : ordered)
        {
            ObjectNode node = mapper.createObjectNode();
            node.put("sectionId", s.path("sectionId").asText());
            node.put("number", s.path("number").asText());
            node.put("title", s.path("title").asText());
            node.putArray("children");
            nodes.put(node.path("sectionId").asText(), node);
        }
        ArrayNode roots = mapper.createArrayNode();
        for (JsonNode s : ordered)
        {
            String sid = s.path("sectionId").asText();
            String parent = s.path("parentId").asText(null);
            ObjectNode node = nodes.get(sid);
            if (parent != null && nodes.containsKey(parent))
            {
                nodes.get(parent).withArray("children").add(node);
            }
            else
            {
                roots.add(node);
            }
        }
        return roots;
    }

    /**
     * 目标树：分组节点 = **唯一候选目标**（groupId/propertyId/targetKind=GROUP）；
     * 叶节点只带 {@code title}（小类归类说明），<b>不带 propertyId</b>——
     * AI 只能输出大类 ID，小类 ID 会因不在候选集而被归并器拒绝（V1.1 §4.2）。
     */
    private ArrayNode buildFormalTree()
    {
        Map<String, ArrayNode> childrenByGroup = new LinkedHashMap<>();
        ArrayNode formalTree = mapper.createArrayNode();
        for (JsonNode g : catalog.groups())
        {
            ObjectNode node = mapper.createObjectNode();
            node.put("groupId", g.path("groupId").asText());
            node.put("number", g.path("sourceCode").asText());
            node.put("title", g.path("labelZh").asText());
            node.put("propertyId", g.path("groupId").asText());
            node.put("targetKind", CmpRequirementCatalog.TARGET_KIND_GROUP);
            ArrayNode children = node.putArray("children");
            childrenByGroup.put(node.path("groupId").asText(), children);
            formalTree.add(node);
        }
        for (JsonNode item : catalog.items())
        {
            ArrayNode children = childrenByGroup.get(item.path("groupId").asText());
            if (children == null)
            {
                continue;
            }
            ObjectNode leaf = mapper.createObjectNode();
            // 仅说明：小类标题用于判断"内容符合哪个小类"，输出时归属其父大类
            leaf.put("title", item.path("labelZh").asText());
            leaf.put("classificationOnly", true);
            children.add(leaf);
        }
        return formalTree;
    }

    /**
     * 保护态与权威占用（r9 整改，两条线分开判定）：
     * <ul>
     * <li><b>条目级保护</b>：任何 v2 正式保存行（无论哪个解析版本）都记 SAVED——
     *     历史待核对条目不得获得 AI 草稿（AF05）；来源版本的待核对提示由既有概览负责。</li>
     * <li><b>权威块占用</b>：复用 {@link CmpRequirementUsageService}（当前结果 v2 值的
     *     {@code items[].blockId}，与保存写入同源）；不可核验或截断即
     *     {@code isUsableForWrite()=false} → <b>整次失败</b>，绝不自动填充。</li>
     * <li><b>人工草稿</b>：请求携带的章节引用经直属块映射展开并入占用集合；
     *     引用未知章节直接拒绝请求。</li>
     * </ul>
     *
     * @return 占用块集合（权威占用 ∪ 人工草稿展开块）
     */
    private Map<String, Set<String>> collectProtectionAndOccupancy(
            String documentId, ResultIdentity identity, AiFillPreviewRequest request,
            Map<String, String> prior, Map<String, List<String>> blockMap,
            Set<String> knownSections) throws CmpException
    {
        // r11：**只读一次**保存记录，条目级保护与块占用都出自这同一份快照——
        // 两次查询之间若有新保存，会导致保护态与占用口径不一致（复核 P1）。
        List<CmpPropertyValue> rows = propertyValueMapper.selectVersionsByDocumentId(documentId);
        // V1.1 §3.2：旧小类值属历史回查，**不占**大类当前覆盖与占用，也不保护 AI 草稿；
        // 因此保护态与占用都只看可写大类（GROUP）的行。
        List<CmpPropertyValue> groupRows = new ArrayList<>();
        for (CmpPropertyValue row : rows)
        {
            if (catalog.isWritableFillTarget(row.getPropertyId()))
            {
                groupRows.add(row);
            }
        }

        // (a) 条目级保护：任意身份的大类正式值
        for (CmpPropertyValue row : groupRows)
        {
            // FW04：判定单源——v2（旧 B2）与 v3（工作台）都算"已有正式保存"，
            // 否则工作台保存过的目标会重新获得 AI 草稿（保护失效）。
            if (!CmpValueSchemas.isStructured(row.getValueJson()))
            {
                continue;
            }
            String pid = row.getPropertyId();
            if (catalog.isWritableFillTarget(pid))
            {
                prior.put(pid, CmpAiFillMerge.STATE_SAVED);
            }
        }

        // (b) 权威块占用（当前结果身份；损坏行/截断 → 不可核验 → 整次失败）
        CmpRequirementUsageService.Usage usage = usageService.computeUsage(groupRows, identity);
        if (!usage.isUsableForWrite())
        {
            log.info("CMP AI 填充占用不可核验 document={} detail={}",
                    documentId, usage.getProblemDetail());
            throw CmpException.conflict(AI_FILL,
                    "内容占用不可核验，AI 填充本次未生成：" + usage.getProblemDetail()
                            + "（请刷新或继续人工）");
        }
        Map<String, Set<String>> occupiedByBlock = new LinkedHashMap<>();
        usage.getPropertyIdsByBlock().forEach((block, owners) ->
                occupiedByBlock.put(block, new LinkedHashSet<>(owners)));

        // (c) 人工草稿：章节引用核验后经直属块映射展开
        if (request.getManualDrafts() != null)
        {
            for (Map.Entry<String, List<String>> e : request.getManualDrafts().entrySet())
            {
                String pid = e.getKey();
                List<String> secs = e.getValue() == null ? new ArrayList<String>() : e.getValue();
                for (String s : secs)
                {
                    if (!knownSections.contains(s))
                    {
                        throw CmpException.badRequest("INVALID_REQUEST",
                                "人工草稿引用了不属于当前解析结果的章节 " + s);
                    }
                }
                // r10：目录外条目的人工草稿直接拒绝——既不进入保护态，也绝不占用真实块
                // V1.1：人工草稿同样只能引用可写大类（小类不是目标）
                if (!catalog.isWritableFillTarget(pid))
                {
                    throw CmpException.badRequest("INVALID_REQUEST",
                            "人工草稿引用了非写入目标（小类或目录外） " + pid);
                }
                // r12：正式保存优先**同时作用于状态与占用**——同一条目已有正式值时，
                // 该草稿被正式保存取代：状态保持 SAVED，其旧引用**不得占用任何块**。
                if (CmpAiFillMerge.STATE_SAVED.equals(prior.get(pid)))
                {
                    continue;
                }
                prior.put(pid, CmpAiFillMerge.STATE_MANUAL_DRAFT);
                for (String s : secs)
                {
                    List<String> blocks = blockMap.get(s);
                    if (blocks != null)
                    {
                        for (String block : blocks)
                        {
                            occupiedByBlock.computeIfAbsent(block, key -> new LinkedHashSet<>()).add(pid);
                        }
                    }
                }
            }
        }
        return occupiedByBlock;
    }

    /** 逐条目响应：四态 + 来源章节回查字段 + 分层原因（AI 推断 / CMP 查证分层）。 */
    private static List<AiFillEntry> buildEntries(
            CmpAiFillMerge.Outcome outcome, Map<String, String> prior,
            Map<String, List<String>> manualDrafts, Map<String, JsonNode> sectionById,
            CmpRequirementCatalog catalog, List<CmpAiFillMerge.Decision> decisions,
            Map<String, Set<String>> occupiedByBlock, Set<String> sameNameForced,
            Set<String> prunedTargets)
    {
        Map<String, CmpAiFillMerge.Rejection> rejectionByPid = new LinkedHashMap<>();
        for (CmpAiFillMerge.Rejection r : outcome.rejections)
        {
            if (r.propertyId != null && !rejectionByPid.containsKey(r.propertyId))
            {
                rejectionByPid.put(r.propertyId, r);
            }
        }
        // 决策索引：生效 MATCHED（来源回查）与 AI 主动转人工（原因码回查）
        Map<String, List<String>> aiSectionsByPid = new LinkedHashMap<>();
        Map<String, String> aiReasonByPid = new LinkedHashMap<>();
        for (CmpAiFillMerge.Decision d : decisions)
        {
            if (CmpAiFillMerge.DECISION_MATCHED.equals(d.decision)
                    && CmpAiFillMerge.STATE_AI_FILLED.equals(outcome.finalStates.get(d.propertyId)))
            {
                // 来源章节已在子树裁剪阶段确定（父章节展开 + 同名后代剔除）
                aiSectionsByPid.put(d.propertyId, new ArrayList<>(new LinkedHashSet<>(d.sectionIds)));
            }
            if (CmpAiFillMerge.DECISION_MANUAL.equals(d.decision)
                    && !aiReasonByPid.containsKey(d.propertyId))
            {
                aiReasonByPid.put(d.propertyId, d.reasonCode);
            }
        }
        // 人工草稿引用（MANUAL_DRAFT 态的来源回查）：请求携带的原始章节引用
        Map<String, List<String>> draftSectionsByPid = manualDrafts == null
                ? new LinkedHashMap<String, List<String>>() : manualDrafts;

        Map<String, String> groupByPid = new LinkedHashMap<>();
        Map<String, String> titleByPid = new LinkedHashMap<>();
        // V1.1：条目集合 = 9 个大类（大类自身 groupId 即其归属）
        for (JsonNode item : catalog.fillTargets())
        {
            String pid = item.path("propertyId").asText();
            groupByPid.put(pid, item.path("groupId").asText(pid));
            titleByPid.put(pid, item.path("labelZh").asText());
        }

        // 分层（T1 契约 aiInferenceVsCmpVerification）：AI 推断原因仅两码——
        // 判不清（AMBIGUOUS_TITLE）或无候选（NO_TITLE_MATCH）；其余（组合非法、
        // 未知引用、重复决策、空章节、占用冲突、未返回）都是 CMP 校验层拒绝。
        List<String> aiLayerCodes = java.util.Arrays.asList(
                "AMBIGUOUS_TITLE", "NO_TITLE_MATCH");

        List<AiFillEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String> e : outcome.finalStates.entrySet())
        {
            String pid = e.getKey();
            String state = e.getValue();
            AiFillEntry entry = new AiFillEntry();
            entry.setPropertyId(pid);
            entry.setGroupId(groupByPid.get(pid));
            entry.setTitle(titleByPid.get(pid));
            entry.setState(state);
            CmpAiFillMerge.Rejection rej = rejectionByPid.get(pid);
            if (CmpAiFillMerge.STATE_AI_FILLED.equals(state))
            {
                fillSourceRefs(entry, aiSectionsByPid.get(pid), sectionById);
                // 同名命中是服务端确定性校验（不是 AI 推断）：标明来源层级与原因
                boolean sameName = sameNameForced.contains(pid);
                entry.setReasonCode(sameName ? "SAME_NAME_MATCH" : "CLEAR_TITLE_MATCH");
                entry.setReasonLayer(sameName ? "CMP_VERIFIED" : "AI_INFERENCE");
                // 同名后代被剔除时来源已是精确章节列表：保存不得再展开后代
                entry.setIncludeDescendants(!prunedTargets.contains(pid));
            }
            else if (CmpAiFillMerge.STATE_MANUAL_DRAFT.equals(state))
            {
                fillSourceRefs(entry, draftSectionsByPid.get(pid), sectionById);
                entry.setReasonLayer("CMP_VERIFIED");
            }
            else if (CmpAiFillMerge.STATE_SAVED.equals(state))
            {
                entry.setReasonLayer("CMP_VERIFIED");
            }
            else
            {
                // AI 主动转人工（合法 MANUAL_REQUIRED 决策）→ 用 AI 推断原因码；
                // 无该条决策 → CMP 判 NO_AI_DECISION；被预检拒绝 → 用拒绝原因（CMP 层）。
                String aiReason = aiReasonByPid.get(pid);
                String code = rej != null ? rej.reason
                        : (aiReason != null ? aiReason : "NO_AI_DECISION");
                entry.setReasonCode(code);
                entry.setReasonLayer(rej != null ? "CMP_VERIFIED"
                        : (aiLayerCodes.contains(code) ? "AI_INFERENCE" : "CMP_VERIFIED"));
                if (rej != null)
                {
                    StringBuilder detail = new StringBuilder();
                    if (rej.blockId != null)
                    {
                        detail.append("block ").append(rej.blockId).append(' ');
                    }
                    if (rej.sectionId != null)
                    {
                        detail.append("section ").append(rej.sectionId).append(' ');
                    }
                    if ("MULTI_CLAIM".equals(rej.detail))
                    {
                        detail.append("与 AI 建议条目争用同一内容：");
                        detail.append(formatRelatedEntries(rej.relatedPropertyIds, titleByPid, prior));
                    }
                    else if ("PROTECTED_OCCUPIED".equals(rej.detail))
                    {
                        detail.append("占用条目：");
                        detail.append(formatRelatedEntries(occupiedByBlock.get(rej.blockId), titleByPid, prior));
                    }
                    else if (rej.detail != null)
                    {
                        detail.append(rej.detail);
                    }
                    String d = detail.toString().trim();
                    if (!d.isEmpty())
                    {
                        entry.setReasonDetail(d);
                    }
                }
            }
            entries.add(entry);
        }
        return entries;
    }

    private static String formatRelatedEntries(Set<String> ids, Map<String, String> titles,
                                               Map<String, String> prior)
    {
        List<String> labels = new ArrayList<>();
        for (String id : ids)
        {
            String state = prior.get(id);
            String qualifier = CmpAiFillMerge.STATE_SAVED.equals(state) ? "（已保存）"
                    : CmpAiFillMerge.STATE_MANUAL_DRAFT.equals(state) ? "（人工草稿）" : "";
            labels.add(titles.containsKey(id) ? titles.get(id) + " [" + id + "]" + qualifier : id);
        }
        return String.join("、", labels);
    }

    private static void fillSourceRefs(AiFillEntry entry, List<String> secs,
                                       Map<String, JsonNode> sectionById)
    {
        List<String> ids = new ArrayList<>();
        List<String> numbers = new ArrayList<>();
        List<Integer> pages = new ArrayList<>();
        if (secs != null)
        {
            for (String s : secs)
            {
                ids.add(s);
                JsonNode node = sectionById.get(s);
                numbers.add(node == null ? null : node.path("number").asText(null));
                JsonNode page = node == null ? null : node.get("headingPage");
                pages.add(page == null || !page.canConvertToInt() ? null : page.asInt());
            }
        }
        entry.setSectionIds(ids);
        entry.setSectionNumbers(numbers);
        entry.setSectionPages(pages);
    }

    private List<Map<String, Object>> toRejectionMaps(List<CmpAiFillMerge.Rejection> rejections)
    {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CmpAiFillMerge.Rejection r : rejections)
        {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("propertyId", r.propertyId);
            m.put("reason", r.reason);
            if (r.blockId != null)
            {
                m.put("blockId", r.blockId);
            }
            if (r.sectionId != null)
            {
                m.put("sectionId", r.sectionId);
            }
            if (r.detail != null)
            {
                m.put("detail", r.detail);
            }
            out.add(m);
        }
        return out;
    }
}
