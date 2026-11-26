package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 原文覆盖统计（TASK-CMP-FILL-WORKSPACE-07 FW03，契约 §2）。
 *
 * <p><b>口径（单一定义点，前端不得自行加减）：</b></p>
 * <ol>
 *   <li>分母 {@code totalBlocks} = 当前已核验结构中 {@code type ∈ {text,table,image}} 且
 *       {@code sectionId != null} 的<b>实块</b>；附录块计入；图片块须有 {@code assetId}
 *       （渲染失败只有告警的不算有效块）。</li>
 *   <li>{@code sectionId == null} 的块单列 {@code unassignedBlocks}，<b>不进分母</b>，
 *       但必须可见可回查（任务书 §3.2 "不能从分母悄悄删除"）。</li>
 *   <li>已关联 {@code linkedBlocks} = 各目标<b>最新有效保存值</b>展开的 blockId 与分母的交集；
 *       {@code unlinked = total - linked}，恒有 {@code linked + unlinked == total}。</li>
 *   <li>同一块被多目标引用：覆盖计数仍为 1，{@code owners} 列出全部目标；
 *       {@code sharedBlocks} = owners 中目标数 ≥ 2 的块数，<b>已包含在 linked 内</b>。</li>
 *   <li>旧版本不造成占用（契约 §2.6）：只取 versionNo 最大的有效行；清除行为有效值本身
 *       但块集为空（释放占用）。</li>
 * </ol>
 *
 * @author ruoyi
 */
@Service
public class CmpFillCoverageService
{
    /** 计入分母的块类型（契约 §2.1）。 */
    private static final Set<String> COUNTED_TYPES = new LinkedHashSet<>(
            java.util.Arrays.asList("text", "table", "image"));

    /** 占用明细上限：超出即标记 truncated（不得用于写入判定）。 */
    public static final int MAX_BLOCKS = CmpRequirementUsageService.MAX_USAGE_BLOCKS;

    private final CmpRequirementCatalog catalog;

    public CmpFillCoverageService(CmpRequirementCatalog catalog)
    {
        this.catalog = catalog;
    }

    /** 归属方（一块可被多目标引用）。 */
    public static final class Owner
    {
        public final String propertyId;
        public final String targetKind;
        public final String labelZh;
        public final String sourceCode;

        Owner(String propertyId, String targetKind, String labelZh, String sourceCode)
        {
            this.propertyId = propertyId;
            this.targetKind = targetKind;
            this.labelZh = labelZh;
            this.sourceCode = sourceCode;
        }

        ObjectNode toJson()
        {
            ObjectNode out = CanonicalJson.obj();
            out.put("propertyId", propertyId);
            out.put("targetKind", targetKind);
            out.put("labelZh", labelZh);
            out.put("sourceCode", sourceCode);
            return out;
        }
    }

    /** 一次覆盖计算的完整结果（响应体 + 写入判定所需的集合）。 */
    public static final class Coverage
    {
        final Set<String> total;
        final Set<String> linked;
        final Set<String> unassigned;
        final Map<String, List<Owner>> owners;
        final boolean verifiable;
        final boolean truncated;
        final String problemDetail;

        Coverage(Set<String> total, Set<String> linked, Set<String> unassigned,
                 Map<String, List<Owner>> owners, boolean verifiable, boolean truncated,
                 String problemDetail)
        {
            this.total = total;
            this.linked = linked;
            this.unassigned = unassigned;
            this.owners = owners;
            this.verifiable = verifiable;
            this.truncated = truncated;
            this.problemDetail = problemDetail;
        }

        /** 是否可用于写入判定（可核验且未截断）。 */
        public boolean isUsableForWrite()
        {
            return verifiable && !truncated;
        }

        public Set<String> totalBlocks()
        {
            return total;
        }

        public Map<String, List<Owner>> owners()
        {
            return owners;
        }

        /** 某块的占用目标（不含指定目标自身）。 */
        public List<Owner> ownersExcept(String blockId, String propertyId)
        {
            List<Owner> out = new ArrayList<>();
            for (Owner owner : owners.getOrDefault(blockId, Collections.<Owner>emptyList()))
            {
                if (!owner.propertyId.equals(propertyId))
                {
                    out.add(owner);
                }
            }
            return out;
        }

        public Set<String> ownerIds(String blockId)
        {
            Set<String> ids = new LinkedHashSet<>();
            for (Owner owner : owners.getOrDefault(blockId, Collections.<Owner>emptyList()))
            {
                ids.add(owner.propertyId);
            }
            return ids;
        }

        public int sharedBlocks()
        {
            int n = 0;
            for (List<Owner> list : owners.values())
            {
                if (list.size() >= 2)
                {
                    n++;
                }
            }
            return n;
        }

        /** 响应体（契约 §4.1）。 */
        public ObjectNode toJson()
        {
            ObjectNode out = CanonicalJson.obj();
            out.put("totalBlocks", total.size());
            out.put("linkedBlocks", linked.size());
            out.put("unlinkedBlocks", total.size() - linked.size());
            out.put("sharedBlocks", sharedBlocks());
            out.put("unassignedBlocks", unassigned.size());
            ArrayNode unassignedIds = out.putArray("unassignedBlockIds");
            unassigned.forEach(unassignedIds::add);
            ArrayNode unlinkedIds = out.putArray("unlinkedBlockIds");
            for (String blockId : orderedUnlinked())
            {
                unlinkedIds.add(blockId);
            }
            ObjectNode ownerNode = out.putObject("owners");
            for (Map.Entry<String, List<Owner>> e : owners.entrySet())
            {
                ArrayNode arr = ownerNode.putArray(e.getKey());
                for (Owner owner : e.getValue())
                {
                    arr.add(owner.toJson());
                }
            }
            out.put("verifiable", verifiable);
            out.put("truncated", truncated);
            if (problemDetail != null)
            {
                out.put("problemDetail", problemDetail);
            }
            return out;
        }

        private List<String> orderedUnlinked()
        {
            List<String> out = new ArrayList<>();
            for (String blockId : total)
            {
                if (!linked.contains(blockId))
                {
                    out.add(blockId);
                }
            }
            return out;
        }
    }

    /**
     * 计算覆盖。
     *
     * @param structure 已核验结构（sections/blocks/assets）
     * @param rows      该文档全部保存行（一次读取，供"最新有效值"选取）
     * @param current   当前结果身份；仅**同身份**的最新有效值参与覆盖。
     *                  旧身份（stale）值仍可回查，但不占当前覆盖（契约 §2.6 / AC22）。
     */
    public Coverage compute(ObjectNode structure, List<CmpPropertyValue> rows, ResultIdentity current)
    {
        Set<String> total = new LinkedHashSet<>();
        Set<String> unassigned = new LinkedHashSet<>();
        for (JsonNode block : structure.path("blocks"))
        {
            String blockId = block.path("blockId").asText(null);
            if (blockId == null || blockId.isEmpty())
            {
                continue;
            }
            String type = block.path("type").asText("");
            if (!COUNTED_TYPES.contains(type))
            {
                continue;
            }
            boolean hasSection = block.path("sectionId").isTextual()
                    && !block.path("sectionId").asText().isEmpty();
            boolean effectiveImage = !"image".equals(type)
                    || (block.path("assetId").isTextual() && !block.path("assetId").asText().isEmpty());
            if (!hasSection)
            {
                unassigned.add(blockId);
                continue;
            }
            if (effectiveImage)
            {
                total.add(blockId);
            }
        }

        Map<String, List<Owner>> owners = new LinkedHashMap<>();
        boolean verifiable = true;
        boolean truncated = false;
        String problem = null;
        Map<String, CmpPropertyValue> latest = latestEffectiveByTarget(rows);
        for (Map.Entry<String, CmpPropertyValue> entry : latest.entrySet())
        {
            String propertyId = entry.getKey();
            CmpPropertyValue row = entry.getValue();
            if (row == null || row.isClearedRow())
            {
                continue;    // 清除行 = 有效值但块集为空（释放占用）
            }
            // V1.1 §3.2：小类值（含旧 v2 行）只作历史回查，**不进入**大类当前覆盖与占用；
            // 只有最新有效的大类保存值才算当前归属。
            if (!isGroupRow(row))
            {
                continue;
            }
            if (!sameIdentity(row, current))
            {
                // 旧结果身份的保存值：来源版本待核对，不计入**当前**覆盖与占用
                continue;
            }
            Set<String> blockIds;
            try
            {
                blockIds = blockIdsOf(row);
            }
            catch (RuntimeException e)
            {
                verifiable = false;
                problem = "属性值 " + row.getId() + "（" + propertyId + "）内容损坏或缺少 blockId";
                continue;
            }
            for (String blockId : blockIds)
            {
                if (!total.contains(blockId))
                {
                    continue;    // 只统计分母内的块（未归属块/已不存在块不形成覆盖）
                }
                List<Owner> list = owners.get(blockId);
                if (list == null)
                {
                    list = new ArrayList<>();
                    owners.put(blockId, list);
                }
                list.add(ownerOf(propertyId, row));
                if (owners.size() > MAX_BLOCKS)
                {
                    truncated = true;
                    problem = "占用块数超过上限 " + MAX_BLOCKS + "，结果不完整";
                }
            }
        }

        Set<String> linked = new LinkedHashSet<>(owners.keySet());
        linked.retainAll(total);
        return new Coverage(total, linked, unassigned, owners, verifiable, truncated, problem);
    }

    /** 每个目标的最新有效保存行（versionNo 最大；含清除行）。 */
    public static Map<String, CmpPropertyValue> latestEffectiveByTarget(List<CmpPropertyValue> rows)
    {
        Map<String, CmpPropertyValue> latest = new LinkedHashMap<>();
        for (CmpPropertyValue row : rows)
        {
            CmpPropertyValue current = latest.get(row.getPropertyId());
            if (current == null || versionOf(row) > versionOf(current))
            {
                latest.put(row.getPropertyId(), row);
            }
        }
        // 只保留结构化值（v2/v3）：v1 演示数据不参与覆盖/占用
        Map<String, CmpPropertyValue> out = new LinkedHashMap<>();
        for (Map.Entry<String, CmpPropertyValue> e : latest.entrySet())
        {
            if (CmpValueSchemas.isStructured(e.getValue().getValueJson()))
            {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    /** 行来源身份是否与当前结果一致（三者全等；任一缺失视为不一致，保守不计入）。 */
    static boolean sameIdentity(CmpPropertyValue row, ResultIdentity current)
    {
        return current != null
                && row.getResultRefJobId() != null
                && row.getResultRefJobId().equals(current.getJobId())
                && row.getResultRefAttemptNo() != null
                && row.getResultRefAttemptNo().equals(current.getAttemptNo())
                && row.getManifestSha256() != null
                && current.getManifestSha256() != null
                && row.getManifestSha256().equalsIgnoreCase(current.getManifestSha256());
    }

    private static int versionOf(CmpPropertyValue row)
    {
        return row.getVersionNo() == null ? 0 : row.getVersionNo().intValue();
    }

    /** 行内 items[].blockId 集合；JSON 损坏或缺 blockId 抛 IllegalStateException。 */
    public static Set<String> blockIdsOf(CmpPropertyValue row)
    {
        JsonNode root;
        try
        {
            root = CanonicalJson.parseObject(row.getValueJson());
        }
        catch (Exception e)
        {
            throw new IllegalStateException("无法解析 value JSON", e);
        }
        JsonNode items = root.path("items");
        if (!items.isArray())
        {
            throw new IllegalStateException("value 缺少 items 数组");
        }
        Set<String> blockIds = new LinkedHashSet<>();
        for (JsonNode item : items)
        {
            String blockId = item.path("blockId").asText(null);
            if (blockId == null || blockId.isEmpty())
            {
                throw new IllegalStateException("item 缺少 blockId");
            }
            blockIds.add(blockId);
        }
        return blockIds;
    }

    private Owner ownerOf(String propertyId, CmpPropertyValue row)
    {
        JsonNode target = catalog.findTarget(propertyId);
        String kind = rowTargetKind(row, target);
        String label = target == null ? propertyId : target.path("labelZh").asText(propertyId);
        String code = target == null ? null : target.path("sourceCode").asText(null);
        return new Owner(propertyId, kind, label, code);
    }

    /** 该行是否为大类（当前可写目标）的保存值。 */
    public boolean isGroupRow(CmpPropertyValue row)
    {
        return CmpRequirementCatalog.TARGET_KIND_GROUP.equals(
                rowTargetKind(row, catalog.findTarget(row.getPropertyId())));
    }

    /**
     * 行的目标类型：优先取 v3 值里的 {@code targetKind}（历史行可能是大类目标），
     * 缺失或非法时按目录判定，最后回落 ITEM（v2 只写叶子）。
     */
    public static String rowTargetKind(CmpPropertyValue row, JsonNode catalogTarget)
    {
        String fromValue = null;
        try
        {
            JsonNode kind = CanonicalJson.parseObject(row.getValueJson()).path("targetKind");
            if (kind.isTextual())
            {
                fromValue = kind.asText();
            }
        }
        catch (Exception ignore)
        {
            // 损坏行由 blockIdsOf 报错，这里只为取类型，忽略
        }
        if (CmpRequirementCatalog.TARGET_KIND_GROUP.equals(fromValue)
                || CmpRequirementCatalog.TARGET_KIND_ITEM.equals(fromValue))
        {
            return fromValue;
        }
        if (catalogTarget != null && catalogTarget.path("targetKind").isTextual())
        {
            return catalogTarget.path("targetKind").asText();
        }
        return CmpRequirementCatalog.TARGET_KIND_ITEM;
    }
}
