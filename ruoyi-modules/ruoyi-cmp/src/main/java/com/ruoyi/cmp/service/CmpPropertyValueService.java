package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.IsoTime;
import org.springframework.stereotype.Service;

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
    public static final String VALUE_SCHEMA_VERSION = "cmp-property-value-1";
    public static final String METHOD = "SECTION_SELECTION";

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpResultService resultService;

    public CmpPropertyValueService(CmpDocumentMapper documentMapper, CmpParseJobMapper parseJobMapper,
                                   CmpPropertyValueMapper propertyValueMapper, CmpResultService resultService)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
        this.resultService = resultService;
    }

    /**
     * B1 预览（不落库）
     */
    public ObjectNode preview(String documentId, PropertyValueRequest request) throws CmpException
    {
        Assembly assembly = assemble(documentId, request);
        ObjectNode response = CanonicalJson.obj();
        response.put("propertyId", request.getPropertyId());
        response.put("businessObjectId", request.getBusinessObjectId());
        response.set("sectionIds", toArray(assembly.requestedSectionIds));
        response.set("resolvedSectionIds", toArray(assembly.resolvedSectionIds));
        response.put("includeDescendants", request.isIncludeDescendants());
        response.put("itemCount", assembly.value.path("items").size());
        response.set("value", assembly.value);
        return response;
    }

    /**
     * B2 保存：追加新版本（version_no+1），旧行不更新
     */
    public PropertyValueView save(String documentId, PropertyValueRequest request) throws CmpException
    {
        Assembly assembly = assemble(documentId, request);
        CmpResultService.VerifiedResult verified = assembly.verified;

        int nextVersion = propertyValueMapper.selectMaxVersion(request.getBusinessObjectId(), request.getPropertyId()) + 1;

        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(request.getBusinessObjectId());
        row.setPropertyId(request.getPropertyId());
        row.setDocumentId(documentId);
        row.setResultRefJobId(verified.getJob().getResultRefJobId());
        row.setResultRefAttemptNo(verified.getJob().getResultRefAttemptNo());
        row.setManifestSha256(verified.getJob().getResultManifestSha256());
        row.setSectionIdsJson(CanonicalJson.canonical(toArray(assembly.resolvedSectionIds)));
        row.setIncludeDescendants(request.isIncludeDescendants());
        row.setValueJson(CanonicalJson.canonical(assembly.value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(assembly.value));
        row.setVersionNo(nextVersion);
        row.setCreatedAt(new Date());
        propertyValueMapper.insert(row);
        return toView(row);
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
        List<PropertyValueView> views = new ArrayList<>();
        if (version != null)
        {
            CmpPropertyValue row = propertyValueMapper.selectByVersion(businessObjectId, propertyId, version);
            if (row == null)
            {
                throw CmpException.notFound("PROPERTY_VALUE_NOT_FOUND", "属性值版本不存在");
            }
            views.add(toView(row));
            return views;
        }
        for (CmpPropertyValue row : propertyValueMapper.selectVersions(businessObjectId, propertyId))
        {
            views.add(toView(row));
        }
        return views;
    }

    /**
     * §6.2 装配
     */
    Assembly assemble(String documentId, PropertyValueRequest request) throws CmpException
    {
        validateRequest(request);
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }

        // resultId 指定结果版本；缺省最新任务
        CmpResultService.VerifiedResult verified;
        if (request.getResultId() != null && !request.getResultId().trim().isEmpty())
        {
            CmpParseJob job = parseJobMapper.selectByPythonJobId(request.getResultId().trim());
            if (job == null || !documentId.equals(job.getDocumentId()))
            {
                throw CmpException.conflict(CmpResultService.NOT_READY, "指定结果不存在");
            }
            verified = resultService.requireVerified(job);
        }
        else
        {
            verified = resultService.requireVerified(documentId);
        }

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
        value.put("schemaVersion", VALUE_SCHEMA_VERSION);
        value.put("method", METHOD);
        value.put("businessObjectId", request.getBusinessObjectId());
        value.put("propertyId", request.getPropertyId());
        value.put("documentId", documentId);
        ObjectNode result = CanonicalJson.obj();
        result.put("jobId", verified.getJob().getResultRefJobId());
        result.put("attemptNo", verified.getJob().getResultRefAttemptNo());
        result.put("manifestSha256", verified.getJob().getResultManifestSha256());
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
        if (request.getBusinessObjectId() == null || request.getBusinessObjectId().trim().isEmpty())
        {
            throw CmpException.badRequest("MISSING_BUSINESS_OBJECT_ID", "businessObjectId 必填");
        }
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

    private static PropertyValueView toView(CmpPropertyValue row)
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
