package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 正式条目概览与历史版本定位（TASK-CMP-ITEMS-01 §7 / §5）。
 *
 * - 概览：一次返回 54 项最新值摘要、状态、当前结果身份与 N/54 计数，避免 54 次逐条请求；
 * - 精确版本：按 valueId 读取，行内 documentId 必须与路由全等，不串文档；
 * - v1 历史只读兼容：按持久化行内容展示，缺定位信息则明确“不可回查”，不降级取最新结果。
 *
 * @author ruoyi
 */
@Service
public class CmpRequirementOverviewService
{
    private static final Logger log = LoggerFactory.getLogger(CmpRequirementOverviewService.class);

    /** 条目状态。 */
    public static final String STATE_EMPTY = "EMPTY";
    public static final String STATE_SAVED = "SAVED";
    public static final String STATE_SOURCE_STALE = "SOURCE_VERSION_STALE";

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpRequirementCatalog catalog;
    private final CmpResultService resultService;
    /** 占用计算（TASK-CMP-UX-IMPORT-02）；无 Spring 时就地新建，只读数据库。 */
    private CmpRequirementUsageService usageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsageService(CmpRequirementUsageService usageService)
    {
        this.usageService = usageService;
    }

    private CmpRequirementUsageService usage()
    {
        if (usageService == null)
        {
            usageService = new CmpRequirementUsageService(propertyValueMapper);
        }
        return usageService;
    }

    public CmpRequirementOverviewService(CmpDocumentMapper documentMapper,
                                         CmpParseJobMapper parseJobMapper,
                                         CmpPropertyValueMapper propertyValueMapper,
                                         CmpRequirementCatalog catalog,
                                         CmpResultService resultService)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
        this.catalog = catalog;
        this.resultService = resultService;
    }

    /**
     * 目录（GET /requirement-catalog）：版本、来源摘要、9 类 54 项，不含文档业务对象 ID。
     */
    public ObjectNode catalog()
    {
        return catalog.describe();
    }

    /**
     * 文档概览（GET /documents/{id}/requirement-values）。
     *
     * 一次返回 54 项：最新值摘要（若有）、状态、当前结果身份与 savedCount/54。
     * “已保存”仅当存在可定位的 v2 记录；v1 演示记录不计入进度。
     */
    public ObjectNode overview(String documentId) throws CmpException
    {
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }

        // 当前结果身份（可选：未发布时为空，概览仍可用）
        ObjectNode resultIdentity = null;
        try
        {
            CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
            resultIdentity = CanonicalJson.obj();
            resultIdentity.put("jobId", verified.getJob().getResultRefJobId());
            resultIdentity.put("attemptNo", verified.getJob().getResultRefAttemptNo());
            resultIdentity.put("manifestSha256", verified.getJob().getResultManifestSha256());
            resultIdentity.put("cmpJobId", verified.getJob().getCmpJobId());
        }
        catch (CmpException e)
        {
            log.info("CMP 概览：当前文档无可用正式结果 document={} reason={}", documentId, e.getErrorCode());
        }

        List<CmpPropertyValue> rows = propertyValueMapper.selectVersionsByDocumentId(documentId);
        Map<String, CmpPropertyValue> latestByProperty = new HashMap<>();
        for (CmpPropertyValue row : rows)
        {
            CmpPropertyValue current = latestByProperty.get(row.getPropertyId());
            if (current == null || row.getVersionNo() > current.getVersionNo())
            {
                latestByProperty.put(row.getPropertyId(), row);
            }
        }

        Set<String> allowed = new HashSet<>();
        ObjectNode out = CanonicalJson.obj();
        out.put("documentId", documentId);
        out.put("businessObjectId", documentId);
        out.put("catalogVersion", catalog.version());
        if (resultIdentity != null)
        {
            out.set("resultIdentity", resultIdentity);
        }
        else
        {
            out.set("resultIdentity", null);
        }

        com.fasterxml.jackson.databind.node.ArrayNode groups = CanonicalJson.mapper().createArrayNode();
        int savedCount = 0;
        for (JsonNode group : catalog.groups())
        {
            ObjectNode g = CanonicalJson.obj();
            String gid = group.path("groupId").asText();
            g.put("groupId", gid);
            g.put("sourceCode", group.path("sourceCode").asText());
            g.put("labelZh", group.path("labelZh").asText());
            g.put("labelEn", group.path("labelEn").asText());
            com.fasterxml.jackson.databind.node.ArrayNode items = CanonicalJson.mapper().createArrayNode();
            for (JsonNode item : catalog.items())
            {
                if (!gid.equals(item.path("groupId").asText()))
                {
                    continue;
                }
                String pid = item.path("propertyId").asText();
                allowed.add(pid);
                ObjectNode it = item.deepCopy();
                CmpPropertyValue latest = latestByProperty.get(pid);
                String state = STATE_EMPTY;
                if (latest != null)
                {
                    // FW04：版本判定收敛到 CmpValueSchemas（v2/v3 均视为正式记录），
                    // 本类不得再出现版本字面量（守卫测试：字面量零出现）。
                    String kind = CmpValueSchemas.kindOf(latest.getValueJson());
                    boolean structured = CmpValueSchemas.V2.equals(kind) || CmpValueSchemas.V3.equals(kind);
                    if (structured)
                    {
                        state = isStale(latest, resultIdentity) ? STATE_SOURCE_STALE : STATE_SAVED;
                        // 复核 P2-1：只有"当前有效"的 SAVED 计入进度；
                        // 来源版本待核对（SOURCE_VERSION_STALE）不算完成，与页面前端口径一致。
                        if (STATE_SAVED.equals(state))
                        {
                            savedCount++;
                        }
                    }
                    else
                    {
                        // v1 演示记录：可读但**不计入**正式 54 项进度
                        state = STATE_EMPTY;
                    }
                    it.put("latestValueId", latest.getId());
                    it.put("versionNo", latest.getVersionNo());
                    // FW04：回报**真实**版本（v2/v3/v1/UNKNOWN），不把 v3 说成 v2——
                    // 前端据此决定能否展示工作台字段（targetKind/sharedBlockIds）。
                    it.put("schemaVersion", kind);
                    it.put("cleared", Boolean.TRUE.equals(latest.getCleared()));
                    it.put("updatedAt", latest.getCreatedAt() == null ? null
                            : latest.getCreatedAt().toInstant().toString());
                }
                it.put("state", state);
                items.add(it);
            }
            g.set("items", items);
            g.put("itemCount", items.size());
            groups.add(g);
        }

        out.set("groups", groups);
        out.put("savedCount", savedCount);
        out.put("totalCount", catalog.items().size());
        return out;
    }

    /** v2 且来源结果与当前结果不同 → 待核对（不是完成态）。 */
    private boolean isStale(CmpPropertyValue row, ObjectNode currentIdentity)
    {
        if (currentIdentity == null)
        {
            return true;
        }
        return !equalsSafe(row.getResultRefJobId(), currentIdentity.path("jobId").asText(null))
                || !equalsSafe(String.valueOf(row.getResultRefAttemptNo()),
                        String.valueOf(currentIdentity.path("attemptNo").asLong(0)))
                || !equalsSafeIgnoreCase(row.getManifestSha256(),
                        currentIdentity.path("manifestSha256").asText(null));
    }

    private static boolean equalsSafe(String a, String b)
    {
        return a != null && b != null && a.equals(b);
    }

    private static boolean equalsSafeIgnoreCase(String a, String b)
    {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    /**
     * 可用内容/占用（GET /documents/{id}/content-usage，TASK-CMP-UX-IMPORT-02 §6.1）。
     *
     * 一次返回当前结果身份与已用块/所有者摘要；**只读**——不创建解析、不保存条目、
     * 不改占用。占用只查数据库，不做对象核验（不触发全资产下载）。
     */
    public ObjectNode contentUsage(String documentId) throws CmpException
    {
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        ResultIdentity identity = null;
        try
        {
            CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
            identity = new ResultIdentity();
            identity.setJobId(verified.getJob().getResultRefJobId());
            identity.setAttemptNo(verified.getJob().getResultRefAttemptNo());
            identity.setManifestSha256(verified.getJob().getResultManifestSha256());
            identity.setCmpJobId(verified.getJob().getCmpJobId());
        }
        catch (CmpException e)
        {
            // 无可用正式结果：占用语义不存在，返回 verifiable=false（前端据此禁用"加入"）
            log.info("CMP 占用：当前文档无可用正式结果 document={} reason={}", documentId, e.getErrorCode());
        }
        CmpRequirementUsageService.Usage usage = usage().computeUsage(documentId, identity);
        return usage().toResponse(documentId, identity, usage);
    }

    /**
     * 精确版本（GET /documents/{id}/property-values/{valueId}）。
     *
     * 行内 documentId 必须与路由全等，否则按不存在处理（不泄露跨文档存在性）。
     */
    public PropertyValueView exactValue(String documentId, Long valueId) throws CmpException
    {
        if (valueId == null)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "valueId 必填");
        }
        CmpPropertyValue row = propertyValueMapper.selectById(valueId);
        if (row == null || !documentId.equals(row.getDocumentId()))
        {
            throw CmpException.notFound("VALUE_NOT_FOUND", "属性值不存在");
        }
        PropertyValueView view = CmpPropertyValueService.toView(row);
        // 复核 P2-3 + .cir2 P2-2：来源可用性按**实际可定位性**判定——
        // 字段齐全但指向不存在/不匹配的任务时，同样明确不可回查（否则页面会
        // 先收到"来源可用"，资产请求又被拒，提示互相矛盾）。
        // 检查仅为数据库行读取（按 manifestSha 定位任务行 + 三元组全等比对），
        // 不做对象下载；实物核验仍发生在资产读取接口。
        view.setSourceAvailable(isSourceLocatable(row));
        // FW04：v2（旧 B2）与 v3（工作台）都不是 legacy；只有 v1/无法判定才标旧版。
        if (!CmpValueSchemas.isStructured(row.getValueJson()))
        {
            // v1 只读兼容：可展示，但标记为旧版；缺定位信息时明确不可回查
            view.setLegacy(Boolean.TRUE);
        }
        return view;
    }

    /**
     * 保存行来源是否**实际可定位**（.cir2 P2-2）。
     *
     * 定位信息 = jobId + attemptNo + manifestSha256 三元组齐全，且数据库中
     * 确实存在携带同一 manifestSha 的任务行，其 documentId/jobId/attemptNo
     * 与保存行全等。任一不成立即视为不可回查，不把"字段齐全"当"可定位"。
     */
    private boolean isSourceLocatable(CmpPropertyValue row)
    {
        if (row.getResultRefJobId() == null
                || row.getResultRefAttemptNo() == null
                || row.getManifestSha256() == null)
        {
            return false;
        }
        CmpParseJob job = parseJobMapper.selectByManifestSha(row.getManifestSha256());
        return job != null
                && row.getDocumentId() != null
                && row.getDocumentId().equals(job.getDocumentId())
                && row.getResultRefJobId().equals(job.getResultRefJobId())
                && row.getResultRefAttemptNo().equals(job.getResultRefAttemptNo());
    }

    /**
     * 历史可用性判定（供历史资产入口）：该保存值的来源是否实际可定位。
     * v2 必带 jobId/attempt/manifestSha；v1 缺则明确不可回查；
     * 字段齐全但指向不存在/不匹配任务时同样拒绝（与 exactValue 状态一致）。
     */
    public CmpPropertyValue requireValueForAsset(String documentId, Long valueId) throws CmpException
    {
        CmpPropertyValue row = exactValueRow(documentId, valueId);
        // 定位信息 = jobId + attemptNo + manifestSha256（实体无 manifestKey 列；
        // manifest 键由服务端按 identity 重新解析，不接受前端传入）
        if (!isSourceLocatable(row))
        {
            throw CmpException.conflict(CmpResultService.UNAVAILABLE,
                    "该版本来源不可定位（缺少定位信息或对应任务不存在），无法回查历史资产");
        }
        return row;
    }

    private CmpPropertyValue exactValueRow(String documentId, Long valueId) throws CmpException
    {
        if (valueId == null)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "valueId 必填");
        }
        CmpPropertyValue row = propertyValueMapper.selectById(valueId);
        if (row == null || !documentId.equals(row.getDocumentId()))
        {
            throw CmpException.notFound("VALUE_NOT_FOUND", "属性值不存在");
        }
        return row;
    }

    public List<String> allowedPropertyIds()
    {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : catalog.items())
        {
            ids.add(item.path("propertyId").asText());
        }
        return ids;
    }
}
