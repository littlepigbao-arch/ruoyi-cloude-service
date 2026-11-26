package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import com.ruoyi.cmp.util.IsoTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Date;

/**
 * 属性值服务（B1/B2/B3，契约 §6.2 服务端装配）
 *
 * 装配规则：
 * <ol>
 *   <li>取每个选中章节的 directBlockIds；includeDescendants 时按 parentId 递归展开全部后代；</li>
 *   <li>合并 blockId 按 order 升序；同 blockId 去重（保留首次）；</li>
 *   <li>text 原样保留；table 保留 rows；image 只保留 assetId 与受控引用；</li>
 *   <li>每项带来源 sectionId/blockId/page/bbox；</li>
 *   <li>章节 warnings 与 block extractionStatus 原样带出。</li>
 * </ol>
 * 服务端从不信任前端传入的正文/资产位置。
 *
 * @author ruoyi
 */
@Service
public class CmpPropertyValueService
{
    /** v1（演示时代）值版本：只读兼容，不再写入。 */
    public static final String VALUE_SCHEMA_VERSION = CmpValueSchemas.V1;
    /** v2（本批正式条目）值版本。 */
    public static final String VALUE_SCHEMA_VERSION_V2 = CmpValueSchemas.V2;
    /** v3（填充工作台）：含 targetKind / sharedBlockIds / cleared。 */
    public static final String VALUE_SCHEMA_VERSION_V3 = CmpValueSchemas.V3;
    private static final Logger log = LoggerFactory.getLogger(CmpPropertyValueService.class);

    public static final String METHOD = "SECTION_SELECTION";
    /** 结果身份与当前核验结果不一致（§5）。 */
    public static final String RESULT_VERSION_CONFLICT = "RESULT_VERSION_CONFLICT";

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpResultService resultService;
    /** 正式条目目录（后端单源）；构造时加载并校验，失败即启动失败。 */
    private final CmpRequirementCatalog catalog;
    /**
     * 写事务边界（独立 Bean，保证 @Transactional 代理生效）。
     *
     * 必须由 Spring 注入代理对象；若在此 `new` 出来，写事务同样不会生效
     * （复核 P1-1 的根因正是同类调用绕过代理）。
     */
    private CmpPropertyValueWriter writer;
    /** 占用计算服务（Spring 注入；无 Spring 时由 writerOrLocal 兜底新建）。 */
    private CmpRequirementUsageService usageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsageService(CmpRequirementUsageService usageService)
    {
        this.usageService = usageService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWriter(CmpPropertyValueWriter writer)
    {
        this.writer = writer;
    }

    /** 无 Spring 环境（单元测试）下的兜底：使用非同事务实现会破坏并发保证，故显式新建。 */
    CmpPropertyValueWriter writerOrLocal()
    {
        return writer != null ? writer
                : new CmpPropertyValueWriter(documentMapper, parseJobMapper,
                        propertyValueMapper,
                        usageService != null ? usageService
                                : new CmpRequirementUsageService(propertyValueMapper));
    }

    public CmpPropertyValueService(CmpDocumentMapper documentMapper, CmpParseJobMapper parseJobMapper,
                                   CmpPropertyValueMapper propertyValueMapper, CmpResultService resultService)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
        this.resultService = resultService;
        this.catalog = new CmpRequirementCatalog();
    }

    /**
     * V1.1 §4.4：旧逐条入口停止写入。
     *
     * <p>写入目标收敛为 9 个 A. 大类后，旧逐条入口（按小类）只保留目录、归类说明与
     * 历史回查。为与工作台**共用同一大类校验**，先调
     * {@link CmpRequirementCatalog#requireWritableFillTarget(String)}：
     * 小类 → {@code FILL_TARGET_NOT_GROUP}（422）、未知 → {@code REQUIREMENT_UNKNOWN}；
     * 即使请求的是大类，本入口也不再承担写入（返回 {@code LEGACY_ENTRY_READ_ONLY}）。</p>
     */
    void requireLegacyEntryReadOnly(PropertyValueRequest request) throws CmpException
    {
        if (request == null)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "请求体必填");
        }
        if (request.getPropertyId() == null || request.getPropertyId().trim().isEmpty())
        {
            throw CmpException.badRequest("MISSING_PROPERTY_ID", "propertyId 必填");
        }
        catalog.requireWritableFillTarget(request.getPropertyId());
        throw CmpException.unprocessable("LEGACY_ENTRY_READ_ONLY",
                "旧逐条入口已停止写入：小类只用于归类说明与历史回查，"
                        + "请在「AI 填充（工作台）/ 整体填充结果」中按大类保存");
    }

    /**
     * B1 预览（不落库）
     */
    public ObjectNode preview(String documentId, PropertyValueRequest request) throws CmpException
    {
        requireLegacyEntryReadOnly(request);
        Assembly assembly = assemble(documentId, request);
        ObjectNode response = CanonicalJson.obj();
        response.put("propertyId", request.getPropertyId());
        response.put("businessObjectId", request.getBusinessObjectId());
        response.set("sectionIds", toArray(assembly.requestedSectionIds));
        response.set("resolvedSectionIds", toArray(assembly.resolvedSectionIds));
        response.put("includeDescendants", request.isIncludeDescendants());
        response.put("itemCount", assembly.value.path("items").size());
        // 复核 P1-2(3)：返回本次装配所用的结果身份，前端据此按**同一版本**取图，
        // 不能用"最新资产"替代，否则预览正文与图片可能来自不同版本。
        response.set("resultIdentity", assembly.value.path("result"));
        response.set("value", assembly.value);
        return response;
    }

    /**
     * B2 保存：追加新版本（version_no+1），旧行不更新
     */
    public PropertyValueView save(String documentId, PropertyValueRequest request) throws CmpException
    {
        requireLegacyEntryReadOnly(request);
        // 慢速读取（manifest/structure/资产实物核验）全部在事务外完成（§4.4）
        Assembly assembly = assemble(documentId, request);
        if (assembly.value.path("items").size() == 0)
        {
            // §4.3：items 为空受控拒绝——不保存空 Value 凑满 54 项
            throw CmpException.unprocessable("EMPTY_VALUE",
                    "所选章节未装配到任何内容，不保存空值");
        }
        // 复核 P1-1：写事务必须在**独立 Bean** 中执行，同类内部调用不会经过
        // Spring 事务代理，行锁/MAX/INSERT 将不在同一事务。此处为跨 Bean 调用。
        // 复核 .cir2 P2-1：把事务外已全量字节核验的身份传入写事务，锁内只做
        // 数据库行身份复核，不再重复下载 manifest/structure/资产。
        return writerOrLocal().writeVersion(documentId, request, assembly.value, assembly.verified);
    }

    /**
     * B3 版本列表（versionNo 降序）/ 指定版本
     */
    public List<PropertyValueView> list(String documentId, String businessObjectId, String propertyId,
                                        Integer version) throws CmpException
    {
        if (businessObjectId == null || businessObjectId.trim().isEmpty()
                || propertyId == null || propertyId.trim().isEmpty())
        {
            throw CmpException.badRequest("MISSING_FILTER", "businessObjectId 与 propertyId 必填");
        }
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        // 复核 P1-3：对象身份必须与路由文档一致；否则客户端可用 documentB 路由
        // 配合 documentA 的对象 ID 读到 A 的值。
        if (!documentId.equals(businessObjectId.trim()))
        {
            throw CmpException.notFound("VALUE_NOT_FOUND", "属性值不存在");
        }
        List<PropertyValueView> views = new ArrayList<>();
        if (version != null)
        {
            CmpPropertyValue row = propertyValueMapper.selectByVersion(businessObjectId, propertyId, version);
            // 行内 documentId 必须与路由全等（防跨文档）
            if (row == null || !documentId.equals(row.getDocumentId()))
            {
                throw CmpException.notFound("VALUE_NOT_FOUND", "属性值不存在");
            }
            views.add(toView(row));
            return views;
        }
        for (CmpPropertyValue row : propertyValueMapper.selectVersions(businessObjectId, propertyId))
        {
            if (documentId.equals(row.getDocumentId()))
            {
                views.add(toView(row));
            }
        }
        return views;
    }

    /**
     * §6.2 装配
     */
    Assembly assemble(String documentId, PropertyValueRequest request) throws CmpException
    {
        return assemble(documentId, request, null);
    }

    Assembly assemble(String documentId, PropertyValueRequest request,
                      CmpResultService.VerifiedResult currentResult) throws CmpException
    {
        validateRequest(request);
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        // §4.1 文档级对象身份：首期 businessObjectId = documentId，由服务端派生。
        // 请求若带 businessObjectId 必须全等；不得再用 BO-DEMO 常量作为正式对象。
        String objectId = document.getDocumentId();
        if (request.getBusinessObjectId() != null
                && !request.getBusinessObjectId().trim().isEmpty()
                && !objectId.equals(request.getBusinessObjectId().trim()))
        {
            throw CmpException.unprocessable("OBJECT_ID_MISMATCH",
                    "businessObjectId 必须与文档一致");
        }
        request.setBusinessObjectId(objectId);
        // §4.2 正式条目：必须在后端目录内；未知/停用 ID 受控拒绝
        if (!catalog.contains(request.getPropertyId()))
        {
            throw CmpException.unprocessable("REQUIREMENT_UNKNOWN",
                    "目录中不存在该条目: " + request.getPropertyId());
        }

        // 复核 P1-2(1)：正式新写一律以**文档当前已核验结果**为准。
        // 不允许调用方用 resultId 指定旧任务，再把前端身份与该旧任务比较——
        // 那会绕过"当前已核验结果"，让旧内容落成新行。历史回查走独立的精确版本入口。
        if (request.getResultId() != null && !request.getResultId().trim().isEmpty())
        {
            throw CmpException.unprocessable("RESULT_ID_NOT_ALLOWED",
                    "正式条目保存不接受指定 resultId，请使用当前结果");
        }
        CmpResultService.VerifiedResult verified = currentResult == null
                ? resultService.requireVerified(documentId) : currentResult;

        // §5 结果身份：前端浏览版本必须与当前核验结果一致，否则 409，不静默换新内容
        requireResultIdentity(verified, request.getResultIdentity());

        ObjectNode structure = verified.getStructure();

        // 章节索引 + 选中校验
        Map<String, JsonNode> sectionsById = new HashMap<>();
        for (JsonNode section : structure.path("sections"))
        {
            sectionsById.put(section.path("sectionId").asText(), section);
        }
        List<String> requested = new ArrayList<>(request.getSectionIds());
        for (String sectionId : requested)
        {
            if (!sectionsById.containsKey(sectionId))
            {
                throw CmpException.unprocessable("UNKNOWN_SECTION", "章节不存在: " + sectionId);
            }
        }

        // 1. 后代展开（按 parentId 递归）
        Set<String> resolved = new LinkedHashSet<>(requested);
        if (request.isIncludeDescendants())
        {
            Deque<String> queue = new ArrayDeque<>(requested);
            while (!queue.isEmpty())
            {
                String parent = queue.poll();
                for (JsonNode section : structure.path("sections"))
                {
                    if (parent.equals(section.path("parentId").asText(null)) && resolved.add(section.path("sectionId").asText()))
                    {
                        queue.offer(section.path("sectionId").asText());
                    }
                }
            }
        }
        // 按章节全局 order 排序（契约：已解析章节集合排序）
        List<String> resolvedSorted = new ArrayList<>(resolved);
        resolvedSorted.sort(Comparator.comparingInt(s -> sectionsById.get(s).path("order").asInt(0)));

        // 2. 合并 blockId（按解析后章节顺序遍历 directBlockIds），去重保留首次
        Map<String, JsonNode> blocksById = new HashMap<>();
        for (JsonNode block : structure.path("blocks"))
        {
            blocksById.put(block.path("blockId").asText(), block);
        }
        Set<String> seenBlocks = new LinkedHashSet<>();
        for (String sectionId : resolvedSorted)
        {
            for (JsonNode blockId : sectionsById.get(sectionId).path("directBlockIds"))
            {
                seenBlocks.add(blockId.asText());
            }
        }
        List<JsonNode> orderedBlocks = new ArrayList<>();
        for (String blockId : seenBlocks)
        {
            JsonNode block = blocksById.get(blockId);
            if (block != null)
            {
                orderedBlocks.add(block);
            }
        }
        orderedBlocks.sort(Comparator.comparingInt(b -> b.path("order").asInt(0)));

        // 3/4. 逐项装配（text 原样 / table 保留 rows / image 受控引用）
        ArrayNode items = CanonicalJson.mapper().createArrayNode();
        for (JsonNode block : orderedBlocks)
        {
            ObjectNode item = CanonicalJson.obj();
            String blockId = block.path("blockId").asText();
            String type = block.path("type").asText();
            item.put("blockId", blockId);
            item.put("type", type);
            item.put("order", block.path("order").asInt());
            item.set("sectionId", block.path("sectionId"));
            item.put("page", block.path("page").asInt());
            item.set("bbox", block.path("bbox"));
            if ("text".equals(type))
            {
                item.set("text", block.path("text"));
            }
            else if ("table".equals(type))
            {
                item.set("rows", block.path("rows"));
                item.set("extractionStatus", block.path("extractionStatus"));
            }
            else if ("image".equals(type))
            {
                item.set("assetId", block.path("assetId"));
                item.set("asset", buildAssetRef(structure, block.path("assetId").asText(null)));
            }
            items.add(item);
        }

        // 5. 章节 warnings 原样带出（限已解析章节）
        ArrayNode warnings = CanonicalJson.mapper().createArrayNode();
        for (JsonNode warning : structure.path("warnings"))
        {
            String sid = warning.path("sectionId").asText(null);
            if (sid == null || resolved.contains(sid))
            {
                warnings.add(warning);
            }
        }

        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", VALUE_SCHEMA_VERSION_V2);
        value.put("businessObjectId", objectId);
        value.put("propertyId", request.getPropertyId());
        value.put("documentId", documentId);
        // requirement 快照全部由服务端从目录填入，不信任前端传来的标题/原文
        value.set("requirement", catalog.requirementSnapshot(request.getPropertyId()));
        ObjectNode result = CanonicalJson.obj();
        result.put("jobId", verified.getJob().getResultRefJobId());
        result.put("attemptNo", verified.getJob().getResultRefAttemptNo());
        result.put("manifestSha256", verified.getJob().getResultManifestSha256());
        result.put("manifestKey", verified.getJob().getResultManifestKey());
        value.set("result", result);
        ObjectNode selection = CanonicalJson.obj();
        selection.set("sectionIds", toArray(requested));
        selection.set("resolvedSectionIds", toArray(resolvedSorted));
        selection.put("includeDescendants", request.isIncludeDescendants());
        value.set("selection", selection);
        value.set("items", items);
        value.set("warnings", warnings);

        return new Assembly(verified, requested, resolvedSorted, value);
    }

    PropertyValueView saveShared(String documentId, PropertyValueRequest request,
                                CmpResultService.VerifiedResult verified) throws CmpException
    {
        requireLegacyEntryReadOnly(request);
        request.setSharedReferences(true);
        Assembly assembly = assemble(documentId, request, verified);
        if (assembly.value.path("items").isEmpty())
        {
            throw CmpException.unprocessable("EMPTY_VALUE", "所选章节没有可保存内容");
        }
        return writerOrLocal().writeVersion(documentId, request, assembly.value, assembly.verified);
    }

    /**
     * §5 结果身份核对：浏览版本必须与服务端当前核验结果一致。
     *
     * 仅凭 jobId 不够——同一 job 的不同 attempt、不同 manifest 字节同样必须视为冲突，
     * 否则页面会拿旧内容配新资产。前端未提供身份时拒绝（不允许"默认最新"静默换内容）。
     */
    void requireResultIdentity(CmpResultService.VerifiedResult verified,
                               ResultIdentity identity) throws CmpException
    {
        if (identity == null
                || isBlank(identity.getJobId())
                || identity.getAttemptNo() == null
                || isBlank(identity.getManifestSha256()))
        {
            throw CmpException.conflict(RESULT_VERSION_CONFLICT,
                    "缺少完整结果身份（jobId/attemptNo/manifestSha256），请刷新后重试");
        }
        String currentJobId = verified.getJob().getResultRefJobId();
        Integer currentAttempt = verified.getJob().getResultRefAttemptNo();
        String currentManifestSha = verified.getJob().getResultManifestSha256();
        boolean same = identity.getJobId().equals(currentJobId)
                && identity.getAttemptNo().equals(currentAttempt)
                && identity.getManifestSha256().equalsIgnoreCase(currentManifestSha);
        if (!same)
        {
            log.warn("CMP 结果版本冲突 document={} 前端={}/{}/{} 服务端={}/{}/{}",
                    verified.getJob().getDocumentId(),
                    identity.getJobId(), identity.getAttemptNo(), identity.getManifestSha256(),
                    currentJobId, currentAttempt, currentManifestSha);
            throw CmpException.conflict(RESULT_VERSION_CONFLICT,
                    "结果版本已变化，请重新加载后再保存");
        }
    }

    private static boolean isBlank(String value)
    {
        return value == null || value.trim().isEmpty();
    }

    private static void validateRequest(PropertyValueRequest request) throws CmpException
    {
        if (request == null)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "请求体必填");
        }
        if (request.getPropertyId() == null || request.getPropertyId().trim().isEmpty())
        {
            throw CmpException.badRequest("MISSING_PROPERTY_ID", "propertyId 必填");
        }
        // TASK-CMP-ITEMS-01 §4.1：businessObjectId 由服务端按路由 documentId 派生，**不再必填**；
        // 若调用方提供，则必须与文档全等（在 assemble 中核对）。
        if (request.getSectionIds() == null || request.getSectionIds().isEmpty())
        {
            throw CmpException.badRequest("MISSING_SECTION_IDS", "sectionIds 必填");
        }
    }

    /**
     * image 受控引用：仅服务端从 structure.assets 查出的 page/type/extractionStatus
     */
    private static ObjectNode buildAssetRef(ObjectNode structure, String assetId)
    {
        ObjectNode ref = CanonicalJson.obj();
        if (assetId == null)
        {
            return ref;
        }
        for (JsonNode asset : structure.path("assets"))
        {
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                ref.put("page", asset.path("page").asInt());
                ref.set("type", asset.path("type"));
                ref.set("extractionStatus", asset.path("extractionStatus"));
                return ref;
            }
        }
        return ref;
    }

    private static ArrayNode toArray(List<String> values)
    {
        ArrayNode array = CanonicalJson.mapper().createArrayNode();
        for (String value : values)
        {
            array.add(value);
        }
        return array;
    }

    /** 行 → 视图（概览/精确版本/列表共用同一形状）。 */
    public static PropertyValueView toView(CmpPropertyValue row)
    {
        PropertyValueView view = new PropertyValueView();
        view.setId(row.getId());
        view.setBusinessObjectId(row.getBusinessObjectId());
        view.setPropertyId(row.getPropertyId());
        view.setDocumentId(row.getDocumentId());
        view.setVersionNo(row.getVersionNo());
        view.setValueSha256(row.getValueSha256());
        view.setIncludeDescendants(Boolean.TRUE.equals(row.getIncludeDescendants()));
        view.setResult(new PropertyValueView.ResultIdentity(
                row.getResultRefJobId(), row.getResultRefAttemptNo(), row.getManifestSha256()));
        view.setCreatedAt(IsoTime.format(row.getCreatedAt()));
        try
        {
            ObjectNode value = (ObjectNode) CanonicalJson.parseObject(row.getValueJson());
            view.setValue(value);
            view.setItemCount(value.path("items").size());
            ObjectNode selection = (ObjectNode) value.path("selection");
            List<String> resolved = new ArrayList<>();
            for (JsonNode sid : selection.path("resolvedSectionIds"))
            {
                resolved.add(sid.asText());
            }
            view.setSectionIds(resolved);
        }
        catch (Exception ignore)
        {
            view.setItemCount(0);
        }
        return view;
    }

    /** 装配中间结果 */
    static final class Assembly
    {
        final CmpResultService.VerifiedResult verified;
        final List<String> requestedSectionIds;
        final List<String> resolvedSectionIds;
        final ObjectNode value;

        Assembly(CmpResultService.VerifiedResult verified, List<String> requestedSectionIds,
                 List<String> resolvedSectionIds, ObjectNode value)
        {
            this.verified = verified;
            this.requestedSectionIds = requestedSectionIds;
            this.resolvedSectionIds = resolvedSectionIds;
            this.value = value;
        }
    }
}
