package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 填充批量保存的**写事务边界**（FW04，契约 §5）。
 *
 * <p>独立 Bean 的意义与 {@link CmpPropertyValueWriter} 相同：`@Transactional` 必须经由
 * Spring 代理生效，同类自调用不会开启事务（本项目历史踩过该坑）。</p>
 *
 * <p>事务内只做数据库行读取与写入：文档行锁 → 复查当前任务身份 → 逐目标版本检查与插入。
 * manifest/structure/资产的字节核验在调用方事务外完成。</p>
 *
 * <p>逐项结果语义：</p>
 * <ul>
 *   <li>校验类失败（未知目标/未知章节/空来源/版本不符/占用冲突）在事务内以**普通返回值**
 *       记录，不抛异常，因此不影响其他目标——无需保存点；</li>
 *   <li>结果身份漂移（锁内身份 ≠ 请求身份）抛 {@link ResultDriftException}，
 *       整笔回滚，由调用方把全部目标改报 {@code UNKNOWN}（如实告知"可能未写入"）。</li>
 * </ul>
 *
 * @author ruoyi
 */
@Service
public class CmpFillWorkspaceWriter
{
    private static final Logger log = LoggerFactory.getLogger(CmpFillWorkspaceWriter.class);

    /** 逐项状态（契约 §5.2）。 */
    public static final String SAVED = "SAVED";
    public static final String UNCHANGED = "UNCHANGED";
    public static final String CONFLICT = "CONFLICT";
    public static final String FAILED = "FAILED";
    public static final String UNKNOWN = "UNKNOWN";

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPropertyValueMapper propertyValueMapper;
    /** 覆盖/占用计算：只读数据库，可在锁内安全调用（与 B2 写路径同口径）。 */
    private final CmpFillCoverageService coverageService;
    /** 操作登记：回执持久化必须与正式值写入**同一事务**（复核 BLOCKED 第四轮）。 */
    private final com.ruoyi.cmp.mapper.CmpFillOperationMapper operationMapper;

    public CmpFillWorkspaceWriter(CmpDocumentMapper documentMapper, CmpParseJobMapper parseJobMapper,
                                  CmpPropertyValueMapper propertyValueMapper,
                                  CmpFillCoverageService coverageService,
                                  com.ruoyi.cmp.mapper.CmpFillOperationMapper operationMapper)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
        this.coverageService = coverageService;
        this.operationMapper = operationMapper;
    }

    /** 一个待写目标（事务外的装配结果 + 事务内的判定结果）。 */
    public static final class Plan
    {
        final String propertyId;
        final String action;                 // SET / CLEAR
        final Integer expectedVersion;
        final boolean sharedReferences;
        final ObjectNode value;              // SET 时非空
        final String clearReason;
        final Set<String> candidateBlocks;
        /** 事务外已判定的失败（未知目标/未知章节/空来源/MALFORMED）；非空则不再写。 */
        final String preErrorCode;
        final String preErrorMessage;

        Plan(String propertyId, String action, Integer expectedVersion, boolean sharedReferences,
             ObjectNode value, String clearReason, Set<String> candidateBlocks,
             String preErrorCode, String preErrorMessage)
        {
            this.propertyId = propertyId;
            this.action = action;
            this.expectedVersion = expectedVersion;
            this.sharedReferences = sharedReferences;
            this.value = value;
            this.clearReason = clearReason;
            this.candidateBlocks = candidateBlocks;
            this.preErrorCode = preErrorCode;
            this.preErrorMessage = preErrorMessage;
        }

        public static Plan set(String propertyId, Integer expectedVersion, boolean shared,
                               ObjectNode value, Set<String> candidateBlocks)
        {
            return new Plan(propertyId, "SET", expectedVersion, shared, value, null,
                    candidateBlocks, null, null);
        }

        public static Plan clear(String propertyId, Integer expectedVersion, String reason)
        {
            return new Plan(propertyId, "CLEAR", expectedVersion, false, null, reason,
                    new LinkedHashSet<String>(), null, null);
        }

        public static Plan invalid(String propertyId, String action, String errorCode, String message)
        {
            return new Plan(propertyId, action, null, false, null, null,
                    new LinkedHashSet<String>(), errorCode, message);
        }
    }

    /** 结果身份漂移：锁内当前结果与请求身份不一致，整笔回滚。 */
    public static final class ResultDriftException extends Exception
    {
        private final String errorCode;

        public ResultDriftException(String errorCode, String message)
        {
            super(message);
            this.errorCode = errorCode;
        }

        public String getErrorCode()
        {
            return errorCode;
        }
    }

    /**
     * 在单个事务内执行整批写入。
     *
     * @param documentId 文档
     * @param requested  请求携带的结果身份
     * @param plans      逐目标计划（顺序即请求顺序）
     * @param owners     块 → 引用它的目标（当前覆盖口径，用作共享判定基准）
     * @param usageUsable 覆盖结论是否可用于写入判定
     * @param usageProblem 不可用原因
     * @return 逐项结果数组（顺序同 plans）
     */
    /**
     * 在单事务内执行整批写入，**并在同一事务内持久化回执**。
     *
     * <p>复核 BLOCKED 第四轮：早前回执由调用方在事务提交后单独写，存在"正式值已提交、回执写失败"
     * 的窗口——重发既拿不到成功回执也会因版本已变而 CONFLICT，等于结果丢失。现在两者同进同退：
     * 回执写失败 → 整批回滚（正式值也不落库）→ 登记撤销 → 可用同一 operationId 重试。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public ObjectNode runBatch(String documentId, String operationId, String claimToken,
                               ResultIdentity requested,
                               List<Plan> plans, ObjectNode structure) throws ResultDriftException
    {
        // ① 锁定文档行
        if (documentMapper.selectByDocumentIdForUpdate(documentId) == null)
        {
            throw new IllegalStateException("文档不存在：" + documentId);
        }
        // ② 锁内权威身份 = 数据库当前任务行（无网络 I/O）
        com.ruoyi.cmp.domain.CmpParseJob current = parseJobMapper.selectLatestByDocumentId(documentId);
        if (current == null || !"SUCCEEDED".equals(current.getNativeState()))
        {
            throw new ResultDriftException(CmpResultService.NOT_READY, "当前解析任务未成功，停止写入");
        }
        ResultIdentity authoritative = new ResultIdentity();
        authoritative.setJobId(current.getResultRefJobId());
        authoritative.setAttemptNo(current.getResultRefAttemptNo());
        authoritative.setManifestSha256(current.getResultManifestSha256());
        if (!sameIdentity(requested, authoritative))
        {
            log.warn("CMP 填充保存结果身份漂移 document={} 请求={} 当前={}",
                    documentId, requested == null ? null : requested.getJobId(), current.getResultRefJobId());
            throw new ResultDriftException(CmpPropertyValueService.RESULT_VERSION_CONFLICT,
                    "结果版本已变化，整批停止写入（请刷新整体结果后重试）");
        }

        // ③ 占用/覆盖在**锁内**重算（复核 BLOCKED 第 3 条）：
        //    锁外快照会让两个并发批次各自读到"空闲"而同时写入。这里用锁内读取的行
        //    重新计算，保证判据与本次插入处于同一临界区。
        CmpFillCoverageService.Coverage coverage = coverageService.compute(structure,
                propertyValueMapper.selectVersionsByDocumentId(documentId), requested);
        Map<String, Set<String>> owners = ownersOf(coverage);
        boolean usageUsable = coverage.isUsableForWrite();
        String usageProblem = coverage.problemDetail;

        // ④ 单一可变占用表：锁内初始为库内最新有效值，随后**随本批实际写入增删**。
        //    复核 BLOCKED 第 3 条：先前只"增"不"减"——
        //      · 前项被版本冲突拒绝却仍占块（误拒后项）；
        //      · 前项成功 CLEAR/改选后释放的块没有归还（后项仍被判占用）。
        //    现规则：每项 SAVED 后先移除该目标在表中的全部占用（清除与改选都释放），再登记其新块。
        Map<String, Set<String>> occupancy = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : owners.entrySet())
        {
            occupancy.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
        }
        List<ObjectNode> results = new ArrayList<>();
        for (Plan plan : plans)
        {
            ObjectNode item = applyOne(documentId, current, plan, occupancy, usageUsable, usageProblem);
            results.add(item);
            if (SAVED.equals(item.path("status").asText()))
            {
                // 先释放：该目标此前占用的块（含 CLEAR 时全部释放、改选时旧块释放）
                for (Set<String> ids : occupancy.values())
                {
                    ids.remove(plan.propertyId);
                }
                // 再登记本次真正写出的块
                if (plan.candidateBlocks != null)
                {
                    for (String blockId : plan.candidateBlocks)
                    {
                        Set<String> ids = occupancy.get(blockId);
                        if (ids == null)
                        {
                            ids = new LinkedHashSet<>();
                            occupancy.put(blockId, ids);
                        }
                        ids.add(plan.propertyId);
                    }
                }
            }
        }
        // ⑤ 同一事务内写回执：与上面的正式值写入同进同退
        ObjectNode response = CanonicalJson.obj();
        response.put("operationId", operationId);
        response.put("committed", true);
        response.set("resultIdentity", CmpFillWorkspaceService.identityJson(requested));
        ArrayNode items = response.putArray("items");
        for (ObjectNode item : results)
        {
            items.add(item);
        }
        response.set("summary", summaryOf(items));
        response.putNull("aborted");
        // 结算必须**命中本次持有的 RUNNING 登记**且恰为 1 行（复核 BLOCKED 第五、六轮）：
        // 条件键是 claimToken（本次登记标识）而不是请求摘要——摘要相同也区分不了两次登记，
        // 旧请求会误把他人重登的记录改成 DONE。
        // 0 行说明登记已被删除或被他人重登：照常提交就会"正式值在、回执不在"，故抛异常回滚。
        int settled = operationMapper.finish(operationId, claimToken,
                CanonicalJson.canonical(response), new Date());
        if (settled != 1)
        {
            throw new IllegalStateException("回执结算未命中本次登记（operationId=" + operationId
                    + "，影响行数=" + settled + "），整批回滚");
        }
        return response;
    }

    /** 逐项状态计数（与回执 summary 同口径）。 */
    static ObjectNode summaryOf(ArrayNode items)
    {
        ObjectNode summary = CanonicalJson.obj();
        String[] states = {SAVED, UNCHANGED, CONFLICT, FAILED, UNKNOWN};
        for (String state : states)
        {
            summary.put(state, 0);
        }
        for (com.fasterxml.jackson.databind.JsonNode item : items)
        {
            String status = item.path("status").asText("");
            if (summary.has(status))
            {
                summary.put(status, summary.path(status).asInt(0) + 1);
            }
        }
        return summary;
    }

    /** coverage → blockId: {propertyId}。 */
    private static Map<String, Set<String>> ownersOf(CmpFillCoverageService.Coverage coverage)
    {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<CmpFillCoverageService.Owner>> e : coverage.owners().entrySet())
        {
            Set<String> ids = new LinkedHashSet<>();
            for (CmpFillCoverageService.Owner owner : e.getValue())
            {
                ids.add(owner.propertyId);
            }
            out.put(e.getKey(), ids);
        }
        return out;
    }

    private ObjectNode applyOne(String documentId, com.ruoyi.cmp.domain.CmpParseJob current, Plan plan,
                                Map<String, Set<String>> occupancy,
                                boolean usageUsable, String usageProblem)
    {
        ObjectNode out = CanonicalJson.obj();
        out.put("propertyId", plan.propertyId);
        out.put("action", plan.action);

        if (plan.preErrorCode != null)
        {
            out.put("status", FAILED);
            out.put("errorCode", plan.preErrorCode);
            out.put("message", plan.preErrorMessage);
            return out;
        }
        if (!usageUsable)
        {
            // 占用不可核验/截断：绝不当"无占用"放行（复核 .cux2 P1-1 口径）
            out.put("status", FAILED);
            out.put("errorCode", CmpRequirementUsageService.USAGE_NOT_VERIFIABLE);
            out.put("message", "占用状态无法完整核对，暂不能保存：" + usageProblem);
            return out;
        }

        // CMP 的对象标识恒等于文档标识（§4.1：businessObjectId 由服务端派生为 documentId），
        // 因此这里第一参传 documentId 与传 businessObjectId 等价；写出时同样落 documentId。
        int latestVersion = propertyValueMapper.selectMaxVersion(documentId, plan.propertyId);
        CmpPropertyValue latestRow = latestRowOf(documentId, plan.propertyId, latestVersion);

        // 版本检查（契约 §5.4）：已有值时必须显式基于某个版本，且必须是最新版本
        if (latestVersion > 0)
        {
            if (plan.expectedVersion == null)
            {
                return conflict(out, null, latestVersion);
            }
            if (plan.expectedVersion.intValue() != latestVersion)
            {
                return conflict(out, plan.expectedVersion, latestVersion);
            }
        }
        else if (plan.expectedVersion != null && plan.expectedVersion.intValue() > 0)
        {
            return conflict(out, plan.expectedVersion, latestVersion);
        }

        if ("CLEAR".equals(plan.action))
        {
            return applyClear(documentId, current, plan, latestRow, latestVersion, out);
        }
        return applySet(documentId, current, plan, latestRow, latestVersion, occupancy, out);
    }

    private ObjectNode conflict(ObjectNode out, Integer expected, int current)
    {
        out.put("status", CONFLICT);
        out.put("errorCode", "FILL_VERSION_CONFLICT");
        out.put("message", "该目标已被修改，请刷新整体结果后再保存");
        if (expected == null)
        {
            out.putNull("expectedVersion");
        }
        else
        {
            out.put("expectedVersion", expected);
        }
        out.put("currentVersion", current);
        return out;
    }

    private ObjectNode applySet(String documentId, com.ruoyi.cmp.domain.CmpParseJob current, Plan plan,
                                CmpPropertyValue latestRow, int latestVersion,
                                Map<String, Set<String>> occupancy, ObjectNode out)
    {
        Set<String> candidate = plan.candidateBlocks == null ? new LinkedHashSet<String>() : plan.candidateBlocks;
        // 共享判定：与"其他目标"占用的块相交
        Set<String> sharedWith = new LinkedHashSet<>();
        List<String> conflicts = new ArrayList<>();
        for (String blockId : candidate)
        {
            Set<String> ownerIds = new LinkedHashSet<>();
            Set<String> blockOwners = occupancy.get(blockId);
            if (blockOwners != null)
            {
                ownerIds.addAll(blockOwners);
            }
            if (ownerIds.isEmpty())
            {
                continue;
            }
            boolean others = false;
            for (String ownerId : ownerIds)
            {
                if (!ownerId.equals(plan.propertyId))
                {
                    others = true;
                    break;
                }
            }
            if (!others)
            {
                continue;    // 占用方只有自己 = 改选，不算冲突
            }
            if (plan.sharedReferences)
            {
                sharedWith.add(blockId);
            }
            else
            {
                conflicts.add(blockId);
            }
        }
        if (!conflicts.isEmpty())
        {
            out.put("status", FAILED);
            out.put("errorCode", CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED);
            out.put("message", "所选内容已被其他目标使用：" + String.join(", ", conflicts));
            ArrayNode arr = out.putArray("conflictBlockIds");
            for (String blockId : conflicts)
            {
                arr.add(blockId);
            }
            return out;
        }

        String valueSha = CanonicalJson.canonicalJsonSha256(plan.value);
        if (latestRow != null && !latestRow.isClearedRow() && valueSha.equals(latestRow.getValueSha256()))
        {
            // 同内容重试：不写新版本（AC18/AC19 收敛）
            out.put("status", UNCHANGED);
            out.put("versionNo", latestRow.getVersionNo());
            out.put("valueId", latestRow.getId());
            out.put("itemCount", plan.value.path("items").size());
            return out;
        }

        CmpPropertyValue row = baseRow(documentId, current, plan, plan.value, valueSha, latestVersion + 1);
        row.setCleared(0);
        propertyValueMapper.insert(row);
        out.put("status", SAVED);
        out.put("versionNo", row.getVersionNo());
        out.put("valueId", row.getId());
        out.put("valueSha256", valueSha);
        out.put("itemCount", plan.value.path("items").size());
        ArrayNode shared = out.putArray("sharedBlockIds");
        for (String blockId : sharedWith)
        {
            shared.add(blockId);
        }
        out.put("cleared", false);
        return out;
    }

    private ObjectNode applyClear(String documentId, com.ruoyi.cmp.domain.CmpParseJob current, Plan plan,
                                  CmpPropertyValue latestRow, int latestVersion, ObjectNode out)
    {
        if (latestRow != null && latestRow.isClearedRow())
        {
            // 已是清除态：幂等
            out.put("status", UNCHANGED);
            out.put("versionNo", latestRow.getVersionNo());
            out.put("valueId", latestRow.getId());
            out.put("cleared", true);
            out.put("itemCount", 0);
            return out;
        }
        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", CmpValueSchemas.V3);
        value.put("businessObjectId", documentId);
        value.put("propertyId", plan.propertyId);
        value.put("documentId", documentId);
        value.put("cleared", true);
        value.put("itemCount", 0);
        ObjectNode previous = CanonicalJson.obj();
        if (latestRow != null)
        {
            previous.put("valueId", latestRow.getId());
            previous.put("versionNo", latestRow.getVersionNo());
        }
        value.set("previous", previous);
        if (plan.clearReason != null && !plan.clearReason.trim().isEmpty())
        {
            value.put("clearedReason", plan.clearReason.trim());
        }
        ArrayNode items = value.putArray("items");
        value.set("items", items);
        String sha = CanonicalJson.canonicalJsonSha256(value);

        CmpPropertyValue row = baseRow(documentId, current, plan, value, sha, latestVersion + 1);
        row.setCleared(1);
        propertyValueMapper.insert(row);
        out.put("status", SAVED);
        out.put("versionNo", row.getVersionNo());
        out.put("valueId", row.getId());
        out.put("valueSha256", sha);
        out.put("cleared", true);
        out.put("itemCount", 0);
        return out;
    }

    private CmpPropertyValue baseRow(String documentId, com.ruoyi.cmp.domain.CmpParseJob current, Plan plan,
                                     ObjectNode value, String valueSha, int nextVersion)
    {
        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(documentId);
        row.setPropertyId(plan.propertyId);
        row.setDocumentId(documentId);
        row.setResultRefJobId(current.getResultRefJobId());
        row.setResultRefAttemptNo(current.getResultRefAttemptNo());
        row.setManifestSha256(current.getResultManifestSha256());
        row.setSectionIdsJson(CanonicalJson.canonical(
                value.path("selection").path("resolvedSectionIds")));
        row.setIncludeDescendants(value.path("selection").path("includeDescendants").asBoolean(false));
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(valueSha);
        row.setVersionNo(nextVersion);
        row.setCreatedAt(new Date());
        return row;
    }

    /** 取该目标最新有效行（versionNo 最大）；无行返回 null。 */
    private CmpPropertyValue latestRowOf(String documentId, String propertyId, int latestVersion)
    {
        if (latestVersion <= 0)
        {
            return null;
        }
        for (CmpPropertyValue row : propertyValueMapper.selectVersions(documentId, propertyId))
        {
            if (row.getVersionNo() != null && row.getVersionNo().intValue() == latestVersion)
            {
                return row;
            }
        }
        return null;
    }

    static boolean sameIdentity(ResultIdentity a, ResultIdentity b)
    {
        return a != null && b != null
                && a.getJobId() != null && a.getJobId().equals(b.getJobId())
                && a.getAttemptNo() != null && a.getAttemptNo().equals(b.getAttemptNo())
                && a.getManifestSha256() != null
                && b.getManifestSha256() != null
                && a.getManifestSha256().equalsIgnoreCase(b.getManifestSha256());
    }

    /** 供调用方构造"整批中止"的响应。 */
    public static ObjectNode abortedItem(String propertyId, String action, String errorCode, String message)
    {
        ObjectNode out = CanonicalJson.obj();
        out.put("propertyId", propertyId);
        out.put("action", action);
        out.put("status", UNKNOWN);
        out.put("errorCode", errorCode);
        out.put("message", message);
        return out;
    }
}
