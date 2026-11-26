package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 填充工作台**只读**视图（TASK-CMP-FILL-WORKSPACE-07 FW03，契约 §4）。
 *
 * <p>一次返回页面所需全部权威数据：源树、正式树（9 大类 + 54 归类说明节点）、覆盖统计、扁平索引。
 * V1.1：只有 9 个大类可写；小类只作说明与历史回查，不计入当前覆盖。</p>
 * 只读数据库与已核验结构；不写库、不触对象存储（图片走既有受控资产入口）。</p>
 *
 * <p>关键口径：正式树各项的 {@code versionNo}/{@code selection} 来自该目标
 * <b>最新有效保存行</b>（含清除行）；{@code stale=true} 表示其来源结果身份与当前
 * 结果不一致——仍可回查，但不计入当前覆盖（契约 §4 / AC22）。</p>
 *
 * @author ruoyi
 */
@Service
public class CmpFillWorkspaceService
{
    private static final Logger log = LoggerFactory.getLogger(CmpFillWorkspaceService.class);

    public static final String CONTRACT_VERSION = CmpRequirementCatalog.FILL_CONTRACT_VERSION;

    private final CmpResultService resultService;
    private final CmpRequirementCatalog catalog;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpFillCoverageService coverageService;

    public CmpFillWorkspaceService(CmpResultService resultService, CmpRequirementCatalog catalog,
                                   CmpPropertyValueMapper propertyValueMapper,
                                   CmpFillCoverageService coverageService)
    {
        this.resultService = resultService;
        this.catalog = catalog;
        this.propertyValueMapper = propertyValueMapper;
        this.coverageService = coverageService;
    }

    // ------------------------------------------------------------------ 整体结果

    /** 整体填充结果（契约 §4）。 */
    public ObjectNode workspace(String documentId) throws CmpException
    {
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        ObjectNode structure = verified.getStructure();
        List<CmpPropertyValue> rows = propertyValueMapper.selectVersionsByDocumentId(documentId);
        ResultIdentity identity = identityOf(verified);
        CmpFillCoverageService.Coverage coverage = coverageService.compute(structure, rows, identity);
        Map<String, CmpPropertyValue> latest = CmpFillCoverageService.latestEffectiveByTarget(rows);

        ObjectNode out = CanonicalJson.obj();
        out.put("contractVersion", CONTRACT_VERSION);
        out.put("documentId", documentId);
        out.put("catalogVersion", catalog.version());
        out.set("resultIdentity", identityJson(identity));
        out.set("sourceTree", sourceTree(structure));
        ArrayNode formalTree = CanonicalJson.mapper().createArrayNode();
        ObjectNode targets = CanonicalJson.obj();
        // V1.1：正式目录仍保留 9 大类 + 54 小类。**只有大类可写**（fillable=true）；
        // 小类是"归类说明 + 历史回查"节点（fillable=false），其保存值只展示、不进当前覆盖。
        for (JsonNode group : catalog.groups())
        {
            String groupId = group.path("groupId").asText();
            ObjectNode groupNode = formalNode(groupId, latest, identity);
            groupNode.put("fillable", true);
            ArrayNode children = groupNode.putArray("children");
            for (JsonNode item : catalog.items())
            {
                if (!groupId.equals(item.path("groupId").asText()))
                {
                    continue;
                }
                ObjectNode leaf = formalNode(item.path("propertyId").asText(), latest, identity);
                leaf.put("fillable", false);
                leaf.put("legacy", true);
                leaf.put("groupId", groupId);
                leaf.set("classification", classificationOf(item));
                children.add(leaf);
            }
            formalTree.add(groupNode);
            // targets 是**扁平索引**（契约 §4）：只保留**可写目标**（9 个大类），
            // 小类通过 formalTree.children 提供归类说明与历史回查，不作为写入目标暴露。
            targets.set(groupId, flatOf(groupNode));
        }
        out.set("formalTree", formalTree);
        out.set("coverage", coverage.toJson());
        out.set("targets", targets);
        out.set("writableTargetIds", CanonicalJson.mapper().valueToTree(catalog.writableTargetIds()));
        out.put("generatedFrom", "LATEST_SAVED");
        return out;
    }

    /** 小类归类说明（V1.1 §1：小类用于解释所属大类收录的内容）。 */
    private static ObjectNode classificationOf(JsonNode item)
    {
        ObjectNode out = CanonicalJson.obj();
        out.put("groupId", item.path("groupId").asText());
        out.put("propertyId", item.path("propertyId").asText());
        out.put("sourceCode", item.path("sourceCode").asText(""));
        out.put("labelZh", item.path("labelZh").asText(""));
        out.put("labelEn", item.path("labelEn").asText(""));
        out.put("sourceMarked", item.path("sourceMarked").asBoolean(false));
        out.put("targetKind", CmpRequirementCatalog.TARGET_KIND_ITEM);
        return out;
    }

    /** 取节点的扁平副本（去掉 children），供 targets 索引使用。 */
    private static ObjectNode flatOf(ObjectNode node)
    {
        ObjectNode copy = node.deepCopy();
        copy.remove("children");
        return copy;
    }

    /** 目标内容汇总（契约 §4.2）：大类当期关联，按文档顺序合并、同块只出现一次。 */
    public ObjectNode targetContent(String documentId, String propertyId) throws CmpException
    {
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        ObjectNode structure = verified.getStructure();
        // V1.1：只有大类有"当期关联内容"；小类只保留说明与历史回查（走既有精确版本接口）。
        JsonNode target = catalog.requireWritableFillTarget(propertyId);
        List<CmpPropertyValue> rows = propertyValueMapper.selectVersionsByDocumentId(documentId);
        Map<String, CmpPropertyValue> latest = CmpFillCoverageService.latestEffectiveByTarget(rows);
        Map<String, List<String>> blockOwners = blockOwnersOf(latest);

        // 本目标（大类）自身的当前有效关联；旧小类值属历史回查，不计入当前内容
        List<String> targetIds = new ArrayList<>();
        targetIds.add(propertyId);

        Set<String> direct = new LinkedHashSet<>();
        Set<String> all = new LinkedHashSet<>();
        int directCount = 0;
        int descendantCount = 0;
        for (String pid : targetIds)
        {
            CmpPropertyValue row = latest.get(pid);
            if (row == null || row.isClearedRow())
            {
                continue;
            }
            Set<String> blocks = safeBlockIds(row);
            if (pid.equals(propertyId))
            {
                direct.addAll(blocks);
                directCount += blocks.size();
            }
            else
            {
                descendantCount += blocks.size();
            }
            all.addAll(blocks);
        }

        ObjectNode out = CanonicalJson.obj();
        out.put("propertyId", propertyId);
        out.put("targetKind", target.path("targetKind").asText());
        out.set("resultIdentity", identityJson(identityOf(verified)));
        out.put("directCount", directCount);
        out.put("descendantCount", descendantCount);
        out.put("mergedCount", all.size());
        ArrayNode items = out.putArray("items");
        Map<String, JsonNode> blockById = new HashMap<>();
        for (JsonNode block : structure.path("blocks"))
        {
            blockById.put(block.path("blockId").asText(), block);
        }
        List<String> ordered = new ArrayList<>(all);
        ordered.sort(Comparator.comparingInt(id -> blockOrder(blockById.get(id))));
        for (String blockId : ordered)
        {
            JsonNode block = blockById.get(blockId);
            ObjectNode item = items.addObject();
            item.put("blockId", blockId);
            item.put("type", block == null ? "text" : block.path("type").asText());
            item.put("order", blockOrder(block));
            item.set("sectionId", block == null ? null : block.path("sectionId"));
            item.put("page", block == null ? 0 : block.path("page").asInt());
            item.set("bbox", block == null ? null : block.path("bbox"));
            if (block != null)
            {
                if ("text".equals(block.path("type").asText()))
                {
                    item.set("text", block.path("text"));
                }
                else if ("table".equals(block.path("type").asText()))
                {
                    item.set("rows", block.path("rows"));
                }
                else if ("image".equals(block.path("type").asText()))
                {
                    item.set("assetId", block.path("assetId"));
                }
            }
            ArrayNode owners = item.putArray("owners");
            for (String ownerId : blockOwners.getOrDefault(blockId, new ArrayList<String>()))
            {
                JsonNode ownerTarget = catalog.findTarget(ownerId);
                ObjectNode owner = owners.addObject();
                owner.put("propertyId", ownerId);
                owner.put("targetKind", ownerTarget == null
                        ? CmpRequirementCatalog.TARGET_KIND_ITEM
                        : ownerTarget.path("targetKind").asText());
                owner.put("labelZh", ownerTarget == null ? ownerId : ownerTarget.path("labelZh").asText(ownerId));
                owner.put("sourceCode", ownerTarget == null ? null : ownerTarget.path("sourceCode").asText(null));
            }
            item.put("direct", direct.contains(blockId));
        }
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private static int blockOrder(JsonNode block)
    {
        return block == null ? Integer.MAX_VALUE : block.path("order").asInt(Integer.MAX_VALUE);
    }

    private static Set<String> safeBlockIds(CmpPropertyValue row)
    {
        try
        {
            return CmpFillCoverageService.blockIdsOf(row);
        }
        catch (RuntimeException e)
        {
            return new LinkedHashSet<>();
        }
    }

    /** blockId → 引用它的目标 ID（最新有效**大类**值口径；小类历史值不参与占用）。 */
    private Map<String, List<String>> blockOwnersOf(Map<String, CmpPropertyValue> latest)
    {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, CmpPropertyValue> e : latest.entrySet())
        {
            if (e.getValue().isClearedRow() || !coverageService.isGroupRow(e.getValue()))
            {
                continue;
            }
            for (String blockId : safeBlockIds(e.getValue()))
            {
                List<String> owners = out.get(blockId);
                if (owners == null)
                {
                    owners = new ArrayList<>();
                    out.put(blockId, owners);
                }
                if (!owners.contains(e.getKey()))
                {
                    owners.add(e.getKey());
                }
            }
        }
        return out;
    }

    /** 源树：白名单字段，按解析 order 保序，父子由 parentId 还原；含直属/子树块计数。 */
    private ArrayNode sourceTree(ObjectNode structure)
    {
        Map<String, Set<String>> directBlocks = new LinkedHashMap<>();
        Map<String, JsonNode> sectionById = new LinkedHashMap<>();
        for (JsonNode section : structure.path("sections"))
        {
            String sid = section.path("sectionId").asText();
            sectionById.put(sid, section);
            Set<String> blocks = new LinkedHashSet<>();
            for (JsonNode blockId : section.path("directBlockIds"))
            {
                blocks.add(blockId.asText());
            }
            directBlocks.put(sid, blocks);
        }
        Map<String, List<String>> children = new LinkedHashMap<>();
        for (JsonNode section : structure.path("sections"))
        {
            String parent = section.path("parentId").asText(null);
            children.computeIfAbsent(parent == null ? "" : parent, k -> new ArrayList<>())
                    .add(section.path("sectionId").asText());
        }
        ArrayNode roots = CanonicalJson.mapper().createArrayNode();
        for (JsonNode section : structure.path("sections"))
        {
            String parent = section.path("parentId").asText(null);
            if (parent == null || !sectionById.containsKey(parent))
            {
                roots.add(sourceNode(section, sectionById, children, directBlocks));
            }
        }
        return roots;
    }

    private ObjectNode sourceNode(JsonNode section, Map<String, JsonNode> sectionById,
                                  Map<String, List<String>> children,
                                  Map<String, Set<String>> directBlocks)
    {
        ObjectNode node = CanonicalJson.obj();
        String sid = section.path("sectionId").asText();
        node.put("sectionId", sid);
        node.put("number", section.path("number").asText(""));
        node.put("title", section.path("title").asText(""));
        node.set("parentId", section.path("parentId"));
        node.put("level", section.path("level").asInt(1));
        node.put("headingPage", section.path("headingPage").asInt(1));
        node.put("kind", section.path("kind").asText("numbered"));
        node.put("appendixLabel", section.path("appendixLabel").asText(""));
        node.put("directBlockCount", directBlocks.getOrDefault(sid, new LinkedHashSet<String>()).size());
        node.put("subtreeBlockCount", subtreeBlocks(sid, children, directBlocks).size());
        ArrayNode kids = node.putArray("children");
        for (String childId : children.getOrDefault(sid, new ArrayList<String>()))
        {
            JsonNode child = sectionById.get(childId);
            if (child != null)
            {
                kids.add(sourceNode(child, sectionById, children, directBlocks));
            }
        }
        return node;
    }

    /** 子树块集合（仅用于计数，不重复进正文）。 */
    private static Set<String> subtreeBlocks(String sectionId, Map<String, List<String>> children,
                                             Map<String, Set<String>> directBlocks)
    {
        Set<String> out = new LinkedHashSet<>();
        Deque<String> pending = new ArrayDeque<>();
        pending.add(sectionId);
        while (!pending.isEmpty())
        {
            String id = pending.removeFirst();
            out.addAll(directBlocks.getOrDefault(id, new LinkedHashSet<String>()));
            pending.addAll(children.getOrDefault(id, new ArrayList<String>()));
        }
        return out;
    }

    /** 正式树节点：目标元数据 + 最新有效保存值摘要。 */
    private ObjectNode formalNode(String propertyId, Map<String, CmpPropertyValue> latest,
                                  ResultIdentity current)
    {
        JsonNode target = catalog.findTarget(propertyId);
        ObjectNode node = CanonicalJson.obj();
        node.put("propertyId", propertyId);
        node.put("targetKind", target == null ? CmpRequirementCatalog.TARGET_KIND_ITEM
                : target.path("targetKind").asText());
        node.put("sourceCode", target == null ? null : target.path("sourceCode").asText(null));
        node.put("labelZh", target == null ? propertyId : target.path("labelZh").asText(propertyId));
        node.put("labelEn", target == null ? propertyId : target.path("labelEn").asText(propertyId));
        CmpPropertyValue row = latest.get(propertyId);
        if (row == null)
        {
            node.putNull("versionNo");
            node.putNull("valueId");
            node.putNull("selection");
            node.put("itemCount", 0);
            node.put("cleared", false);
            node.put("stale", false);
            return node;
        }
        node.put("versionNo", row.getVersionNo());
        node.put("valueId", row.getId());
        node.put("cleared", row.isClearedRow());
        node.put("stale", isStale(row, current));
        node.put("itemCount", row.isClearedRow() ? 0 : itemCountOf(row));
        if (row.isClearedRow())
        {
            node.putNull("selection");
        }
        else
        {
            node.set("selection", selectionOf(row, current));
        }
        return node;
    }

    private static int itemCountOf(CmpPropertyValue row)
    {
        try
        {
            return CanonicalJson.parseObject(row.getValueJson()).path("items").size();
        }
        catch (Exception e)
        {
            return 0;
        }
    }

    private ObjectNode selectionOf(CmpPropertyValue row, ResultIdentity current)
    {
        ObjectNode selection = CanonicalJson.obj();
        ArrayNode sectionIds = selection.putArray("sectionIds");
        ArrayNode resolved = selection.putArray("resolvedSectionIds");
        boolean includeDescendants = Boolean.TRUE.equals(row.getIncludeDescendants());
        try
        {
            JsonNode value = CanonicalJson.parseObject(row.getValueJson());
            JsonNode sel = value.path("selection");
            for (JsonNode sid : sel.path("sectionIds"))
            {
                sectionIds.add(sid.asText());
            }
            for (JsonNode sid : sel.path("resolvedSectionIds"))
            {
                resolved.add(sid.asText());
            }
            if (sel.path("includeDescendants").isBoolean())
            {
                includeDescendants = sel.path("includeDescendants").asBoolean();
            }
        }
        catch (Exception e)
        {
            if (row.getSectionIdsJson() != null)
            {
                try
                {
                    for (JsonNode sid : CanonicalJson.parseObject(row.getSectionIdsJson()))
                    {
                        resolved.add(sid.asText());
                        sectionIds.add(sid.asText());
                    }
                }
                catch (Exception ignore)
                {
                    // 损坏行：selection 仍返回空数组，由 stale/告警提示
                }
            }
        }
        selection.put("includeDescendants", includeDescendants);
        selection.set("resultIdentity", identityJson(identityOfRow(row)));
        return selection;
    }

    /** 保存行的来源身份与当前结果是否不一致（旧版本 → 待核对，不计入当前覆盖）。 */
    public static boolean isStale(CmpPropertyValue row, ResultIdentity current)
    {
        if (current == null)
        {
            return true;
        }
        return !equalsSafe(row.getResultRefJobId(), current.getJobId())
                || row.getResultRefAttemptNo() == null
                || !row.getResultRefAttemptNo().equals(current.getAttemptNo())
                || !equalsSafeIgnoreCase(row.getManifestSha256(), current.getManifestSha256());
    }

    private static boolean equalsSafe(String a, String b)
    {
        return a != null && a.equals(b);
    }

    private static boolean equalsSafeIgnoreCase(String a, String b)
    {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    public static ResultIdentity identityOf(CmpResultService.VerifiedResult verified)
    {
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(verified.getJob().getResultRefJobId());
        identity.setAttemptNo(verified.getJob().getResultRefAttemptNo());
        identity.setManifestSha256(verified.getJob().getResultManifestSha256());
        identity.setCmpJobId(verified.getJob().getCmpJobId());
        return identity;
    }

    static ResultIdentity identityOfRow(CmpPropertyValue row)
    {
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(row.getResultRefJobId());
        identity.setAttemptNo(row.getResultRefAttemptNo());
        identity.setManifestSha256(row.getManifestSha256());
        return identity;
    }

    static ObjectNode identityJson(ResultIdentity identity)
    {
        ObjectNode out = CanonicalJson.obj();
        if (identity == null)
        {
            return out;
        }
        out.put("cmpJobId", identity.getCmpJobId());
        out.put("jobId", identity.getJobId());
        out.put("attemptNo", identity.getAttemptNo());
        out.put("manifestSha256", identity.getManifestSha256());
        return out;
    }
}
