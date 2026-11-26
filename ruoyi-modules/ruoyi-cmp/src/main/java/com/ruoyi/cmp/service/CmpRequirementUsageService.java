package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 内容占用计算（TASK-CMP-UX-IMPORT-02 §5.2）。
 *
 * <p>占用键 = {@code documentId + 完整 resultIdentity(jobId, attemptNo, manifestSha256) + blockId}。
 * 判定依据是该结果版本下**现存已成功 v2 行**的 {@code items[].blockId} 并集——
 * 不是前端传入的 sectionIds，也不是弹窗缓存。</p>
 *
 * <p>本类**只读数据库**，不做任何对象存储访问，因此可以直接在写事务内调用
 * （§5.3 要求占用查询在锁内完成且不触 MinIO）。</p>
 *
 * <p>占用无法可靠计算（v2 行 JSON 损坏、缺 blockId）时返回 {@code verifiable=false}，
 * 调用方必须**拒绝保存**而不是当作"无占用"继续。</p>
 *
 * @author ruoyi
 */
@Service
public class CmpRequirementUsageService
{
    private static final Logger log = LoggerFactory.getLogger(CmpRequirementUsageService.class);

    /** 单次返回的最大占用块数（§7 上限；超出不得给出"剩余全部可用"结论）。 */
    public static final int MAX_USAGE_BLOCKS = 5000;

    /** 占用冲突错误码（HTTP 409）。 */
    public static final String CONTENT_ALREADY_ASSIGNED = "CONTENT_ALREADY_ASSIGNED";
    /** 占用状态无法可靠计算（HTTP 409）。 */
    public static final String USAGE_NOT_VERIFIABLE = "USAGE_NOT_VERIFIABLE";

    private final CmpPropertyValueMapper propertyValueMapper;

    public CmpRequirementUsageService(CmpPropertyValueMapper propertyValueMapper)
    {
        this.propertyValueMapper = propertyValueMapper;
    }

    /** 占用汇总结果。 */
    public static final class Usage
    {
        private final boolean verifiable;
        private final Map<String, Set<String>> propertyIdsByBlock;
        private final Map<String, Set<Long>> valueIdsByBlock;
        private final boolean truncated;
        private final String problemDetail;

        Usage(boolean verifiable, Map<String, Set<String>> propertyIdsByBlock,
              Map<String, Set<Long>> valueIdsByBlock, boolean truncated, String problemDetail)
        {
            this.verifiable = verifiable;
            this.propertyIdsByBlock = propertyIdsByBlock;
            this.valueIdsByBlock = valueIdsByBlock;
            this.truncated = truncated;
            this.problemDetail = problemDetail;
        }

        public boolean isVerifiable()
        {
            return verifiable;
        }

        public boolean isTruncated()
        {
            return truncated;
        }

        /** 权威块占用（blockId → 占用条目集合；当前结果 v2 值 items[].blockId）。 */
        public Map<String, Set<String>> getPropertyIdsByBlock()
        {
            return propertyIdsByBlock;
        }

        /**
         * 是否**可用于写入判定**（复核 .cux2 P1-1）。
         *
         * 截断结果只覆盖部分已用块，据此判断冲突会把截断点之后的内容误当空闲；
         * 因此只有「可核验 且 未截断」才能用于放行写入。展示接口可返回截断子集，
         * 但必须同时给出 truncated=true 让前端禁用操作。
         */
        public boolean isUsableForWrite()
        {
            return verifiable && !truncated;
        }

        public String getProblemDetail()
        {
            return problemDetail;
        }

        public int blockCount()
        {
            return propertyIdsByBlock.size();
        }

        public boolean isBlockUsed(String blockId)
        {
            return blockId != null && propertyIdsByBlock.containsKey(blockId);
        }

        /** 与候选块求交集，返回被占用的 blockId（保持候选顺序）。 */
        public List<String> intersect(Set<String> candidateBlockIds)
        {
            List<String> conflicts = new ArrayList<>();
            if (candidateBlockIds == null)
            {
                return conflicts;
            }
            for (String blockId : candidateBlockIds)
            {
                if (isBlockUsed(blockId))
                {
                    conflicts.add(blockId);
                }
            }
            return conflicts;
        }

        public Set<String> propertyIdsOf(String blockId)
        {
            return propertyIdsByBlock.getOrDefault(blockId, new LinkedHashSet<>());
        }

        public Set<Long> valueIdsOf(String blockId)
        {
            return valueIdsByBlock.getOrDefault(blockId, new LinkedHashSet<>());
        }
    }

    /**
     * 计算某文档在某结果身份下的占用。
     *
     * @param identity 当前结果身份；为 null 时返回不可核验（无结果就没有占用语义）
     */
    public Usage computeUsage(String documentId, ResultIdentity identity)
    {
        Map<String, Set<String>> byProperty = new LinkedHashMap<>();
        Map<String, Set<Long>> byValue = new LinkedHashMap<>();
        if (identity == null || identity.getJobId() == null || identity.getAttemptNo() == null
                || identity.getManifestSha256() == null)
        {
            return new Usage(false, byProperty, byValue, false, "缺少完整结果身份，无法计算占用");
        }

        return computeUsage(propertyValueMapper.selectVersionsByDocumentId(documentId), identity);
    }

    /**
     * 计算占用（r11）：**基于调用方提供的同一份保存记录快照**。
     *
     * 供 AI 填充预览使用——条目级保护与块占用必须出自同一次读取，
     * 否则两次查询之间的新保存会导致保护态与占用口径不一致（r11 复核 P1）。
     * 判据（v2 / 同身份 / items[].blockId / 损坏行 / 截断）与本类完全一致——
     * 这是唯一实现点，{@link #computeUsage(String, ResultIdentity)} 委托至此。
     *
     * @param rows     保存记录快照（调用方读取一次）
     * @param identity 当前结果身份；为 null 时返回不可核验
     */
    public Usage computeUsage(List<CmpPropertyValue> rows, ResultIdentity identity)
    {
        Map<String, Set<String>> byProperty = new LinkedHashMap<>();
        Map<String, Set<Long>> byValue = new LinkedHashMap<>();
        if (identity == null || identity.getJobId() == null || identity.getAttemptNo() == null
                || identity.getManifestSha256() == null)
        {
            return new Usage(false, byProperty, byValue, false, "缺少完整结果身份，无法计算占用");
        }
        int scanned = 0;
        for (CmpPropertyValue row : rows)
        {
            if (!isStructured(row))
            {
                continue;  // v1 历史只读，不参与占用计算
            }
            if (!sameIdentity(row, identity))
            {
                continue;  // 不同结果版本不互相污染
            }
            Set<String> blockIds = extractBlockIds(row);
            if (blockIds == null)
            {
                // 损坏行：不能当作"无占用"继续保存，错误需可定位到行
                log.warn("CMP 占用不可核验 valueId={} propertyId={}",
                        row.getId(), row.getPropertyId());
                return new Usage(false, byProperty, byValue, false,
                        "属性值 " + row.getId() + "（" + row.getPropertyId() + "）内容损坏或缺少 blockId");
            }
            for (String blockId : blockIds)
            {
                byProperty.computeIfAbsent(blockId, k -> new LinkedHashSet<>()).add(row.getPropertyId());
                byValue.computeIfAbsent(blockId, k -> new LinkedHashSet<>()).add(row.getId());
            }
            scanned++;
            if (byProperty.size() > MAX_USAGE_BLOCKS)
            {
                // 复核 .cux2 P1-1：截断后的集合**不完整**，绝不能用于写入判定——
                // 否则位于截断点之后的历史已用块会被误当空闲而重复保存。
                // 这里继续扫描（只为给出可展示的子集）并用 truncated 明确标记；
                // 写路径必须拒绝 truncated（isUsableForWrite()）。
                log.warn("CMP 占用超过上限 上限={}（结果不完整，仅可展示）",
                        MAX_USAGE_BLOCKS);
                return new Usage(true, byProperty, byValue, true,
                        "占用块数超过上限 " + MAX_USAGE_BLOCKS + "，结果不完整");
            }
        }
        log.debug("CMP 占用计算完成 扫描v2行={} 块数={}", scanned, byProperty.size());
        return new Usage(true, byProperty, byValue, false, null);
    }

    /** 转成接口响应（§6.1）。 */
    public ObjectNode toResponse(String documentId, ResultIdentity identity, Usage usage)
    {
        ObjectNode root = CanonicalJson.obj();
        root.put("documentId", documentId);
        if (identity == null)
        {
            root.putNull("resultIdentity");
        }
        else
        {
            ObjectNode id = root.putObject("resultIdentity");
            id.put("jobId", identity.getJobId());
            id.put("attemptNo", identity.getAttemptNo());
            id.put("manifestSha256", identity.getManifestSha256());
            id.put("cmpJobId", identity.getCmpJobId());
        }
        root.put("verifiable", usage.isVerifiable());
        root.put("truncated", usage.isTruncated());
        root.put("usedBlockCount", usage.blockCount());
        if (usage.getProblemDetail() != null)
        {
            root.put("problemDetail", usage.getProblemDetail());
        }
        ArrayNode blocks = root.putArray("blocks");
        for (String blockId : usage.propertyIdsByBlock.keySet())
        {
            ObjectNode item = blocks.addObject();
            item.put("blockId", blockId);
            ArrayNode props = item.putArray("propertyIds");
            usage.propertyIdsOf(blockId).forEach(props::add);
            ArrayNode values = item.putArray("valueIds");
            usage.valueIdsOf(blockId).forEach(values::add);
        }
        return root;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 是否参与占用统计的正式值（FW04：判定单源 CmpValueSchemas）。
     * v2（旧 B2）与 v3（工作台）都参与；v1 与无法判定的行不参与。
     */
    private static boolean isStructured(CmpPropertyValue row)
    {
        return CmpValueSchemas.isStructured(row.getValueJson());
    }

    private static boolean sameIdentity(CmpPropertyValue row, ResultIdentity identity)
    {
        return identity.getJobId().equals(row.getResultRefJobId())
                && identity.getAttemptNo().equals(row.getResultRefAttemptNo())
                && row.getManifestSha256() != null
                && row.getManifestSha256().equalsIgnoreCase(identity.getManifestSha256());
    }

    /**
     * 从 v2 行提取 items[].blockId 集合；JSON 无法解析或缺 blockId 时返回 null（不可核验）。
     */
    private static Set<String> extractBlockIds(CmpPropertyValue row)
    {
        String json = row.getValueJson();
        if (json == null || json.trim().isEmpty())
        {
            return null;
        }
        JsonNode root;
        try
        {
            root = CanonicalJson.parseObject(json);
        }
        catch (Exception e)
        {
            return null;
        }
        JsonNode items = root.path("items");
        if (!items.isArray())
        {
            return null;
        }
        Set<String> blockIds = new LinkedHashSet<>();
        for (JsonNode item : items)
        {
            String blockId = item.path("blockId").asText(null);
            if (blockId == null || blockId.isEmpty())
            {
                return null;
            }
            blockIds.add(blockId);
        }
        return blockIds;
    }
}
