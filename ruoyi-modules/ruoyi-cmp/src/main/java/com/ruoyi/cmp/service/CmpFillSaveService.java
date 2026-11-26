package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpFillOperation;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpFillOperationMapper;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import com.ruoyi.cmp.util.CmpValueSchemas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 填充批量保存编排（FW04，契约 §5）：校验 → 装配 → 幂等登记 → 事务写入 → 回执。
 *
 * <p>分工：本类负责**慢速/无锁**部分（结果核验、结构装配、幂等登记与回执组装），
 * 事务内的行锁、版本检查与插入由 {@link CmpFillWorkspaceWriter} 完成。</p>
 *
 * <p>幂等（§5.3）：`operationId` 是幂等键，登记在 `cmp_fill_operation`。同一 ID：
 * 已 DONE → 原样返回已存回执；请求摘要不同 → 409 `OPERATION_ID_REUSED`；
 * 仍在 RUNNING → 逐项 `UNKNOWN`（提示稍后核对）；整批中止 → 撤销登记以便重试收敛。</p>
 *
 * @author ruoyi
 */
@Service
public class CmpFillSaveService
{
    private static final Logger log = LoggerFactory.getLogger(CmpFillSaveService.class);

    public static final String OPERATION_ID_REUSED = "OPERATION_ID_REUSED";
    public static final String MISSING_OPERATION_ID = "MISSING_OPERATION_ID";
    public static final String FILL_TARGET_MALFORMED = "FILL_TARGET_MALFORMED";

    private static final int MAX_TARGETS = 200;

    private final CmpResultService resultService;
    private final CmpRequirementCatalog catalog;
    private final CmpPropertyValueMapper propertyValueMapper;
    private final CmpFillCoverageService coverageService;
    private final CmpFillWorkspaceWriter writer;
    private final CmpFillOperationMapper operationMapper;

    public CmpFillSaveService(CmpResultService resultService, CmpRequirementCatalog catalog,
                              CmpPropertyValueMapper propertyValueMapper,
                              CmpFillCoverageService coverageService,
                              CmpFillWorkspaceWriter writer,
                              CmpFillOperationMapper operationMapper)
    {
        this.resultService = resultService;
        this.catalog = catalog;
        this.propertyValueMapper = propertyValueMapper;
        this.coverageService = coverageService;
        this.writer = writer;
        this.operationMapper = operationMapper;
    }

    /** 批量保存（契约 §5）。 */
    public ObjectNode save(String documentId, ObjectNode request) throws CmpException
    {
        String operationId = request.path("operationId").asText("");
        if (operationId.trim().isEmpty())
        {
            throw CmpException.badRequest(MISSING_OPERATION_ID, "operationId 必填（幂等键）");
        }
        if (!operationId.matches("^[A-Za-z0-9_-]{1,64}$"))
        {
            throw CmpException.badRequest(MISSING_OPERATION_ID, "operationId 只允许 1-64 位 [A-Za-z0-9_-]");
        }
        ResultIdentity requested = readIdentity(request.path("resultIdentity"));
        JsonNode targets = request.path("targets");
        if (!targets.isArray() || targets.size() == 0)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "targets 必填且非空");
        }
        if (targets.size() > MAX_TARGETS)
        {
            throw CmpException.badRequest("INVALID_REQUEST", "targets 超过上限 " + MAX_TARGETS);
        }

        String requestSha = CanonicalJson.canonicalJsonSha256(request);
        CmpFillOperation existing = operationMapper.selectByOperationId(operationId);
        if (existing != null)
        {
            return replay(existing, requestSha, operationId, requested, targets);
        }
        // 每次登记分配独立标识：结算/超时删除/异常清理都按它执行，
        // 这样"同内容重新登记"与旧请求也能区分（复核 BLOCKED 第六轮）。
        String claimToken = newClaimToken();
        CmpFillOperation register = new CmpFillOperation();
        register.setOperationId(operationId);
        register.setDocumentId(documentId);
        register.setRequestSha256(requestSha);
        register.setClaimToken(claimToken);
        register.setState(CmpFillOperation.STATE_RUNNING);

        // 抢占登记（复核 BLOCKED 第七轮）：`insertIfAbsent` 返回 0 后，登记可能**已被撤销**，
        // 此时重读为 null——旧实现把 null 直接交给 replay 会抛 NPE。
        // 现在：null 视为"名额又空了"，重新生成 claimToken 再抢；抢满次数仍失败则给明确可重试响应。
        boolean acquired = false;
        for (int attempt = 0; attempt < REGISTER_ATTEMPTS && !acquired; attempt++)
        {
            if (attempt > 0)
            {
                claimToken = newClaimToken();
                register.setClaimToken(claimToken);
            }
            register.setCreatedAt(new Date());
            register.setUpdatedAt(new Date());
            if (operationMapper.insertIfAbsent(register) == 1)
            {
                acquired = true;
                break;
            }
            existing = operationMapper.selectByOperationId(operationId);
            if (existing != null)
            {
                // 并发同 ID：另一个请求持有登记，本次按"进行中/已结算"处理
                return replay(existing, requestSha, operationId, requested, targets);
            }
            // existing == null：登记在两次调用之间被撤销 → 继续下一轮重试
        }
        if (!acquired)
        {
            log.warn("CMP 填充登记抢占失败 document={} operation={} attempts={}",
                    documentId, operationId, REGISTER_ATTEMPTS);
            throw CmpException.conflict("OPERATION_REGISTRATION_RACE",
                    "同一操作编号正被其他请求占用，请稍后用同一 operationId 重试");
        }

        try
        {
            // 回执已在 writer 的同一事务内持久化（同进同退），此处直接返回
            return execute(documentId, operationId, claimToken, requested, targets);
        }
        catch (CmpFillWorkspaceWriter.ResultDriftException drift)
        {
            // 整笔未写入：只撤销**本次持有**的登记（按 claimToken 条件删除）。
            // 旧请求失败后不得删除他人重新登记的记录，否则新请求的回执凭空消失。
            operationMapper.deleteIfClaimed(operationId, claimToken);
            ObjectNode response = abortedResponse(operationId, requested, targets,
                    drift.getErrorCode(), drift.getMessage());
            log.warn("CMP 填充批量保存整批中止 document={} operation={} reason={}",
                    documentId, operationId, drift.getErrorCode());
            return response;
        }
        catch (CmpException e)
        {
            operationMapper.deleteIfClaimed(operationId, claimToken);
            throw e;
        }
        catch (RuntimeException e)
        {
            operationMapper.deleteIfClaimed(operationId, claimToken);
            throw e;
        }
    }

    /** 查询已存回执（AC19：响应丢失后刷新核对）。 */
    public ObjectNode operation(String documentId, String operationId) throws CmpException
    {
        CmpFillOperation operation = operationMapper.selectByOperationId(operationId);
        if (operation == null || !documentId.equals(operation.getDocumentId()))
        {
            throw CmpException.notFound("OPERATION_NOT_FOUND", "操作记录不存在");
        }
        ObjectNode out;
        if (operation.isDone() && operation.getResultJson() != null)
        {
            try
            {
                out = (ObjectNode) CanonicalJson.parseObject(operation.getResultJson());
            }
            catch (Exception e)
            {
                throw CmpException.notFound("OPERATION_NOT_FOUND", "操作回执损坏");
            }
        }
        else
        {
            out = CanonicalJson.obj();
            out.put("operationId", operationId);
            out.put("committed", false);
            out.set("items", CanonicalJson.mapper().createArrayNode());
            out.put("state", operation.getState());
        }
        out.put("state", operation.getState());
        return out;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 重放判定。
     *
     * <p>RUNGING 超时清理：若登记停在 RUNNING 超过 {@link #STALE_RUNNING_MILLIS}（进程崩溃/连接断开
     * 导致从未结算），允许按"过期"重新执行——否则该 operationId 会被永久锁死，页面永远只能看到
     * "进行中"。过期阈值远大于正常批量保存耗时（本地为毫秒级，现场最坏也就秒级）。</p>
     */
    private static final long STALE_RUNNING_MILLIS = 10L * 60L * 1000L;

    /** 登记抢占的最大尝试次数（每次重生成 claimToken；极小值即可，避免忙等）。 */
    private static final int REGISTER_ATTEMPTS = 3;

    private static String newClaimToken()
    {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private ObjectNode replay(CmpFillOperation existing, String requestSha, String operationId,
                              ResultIdentity requested, JsonNode targets) throws CmpException
    {
        // 判定顺序（复核 BLOCKED 后修正，四条互不越权）：
        //   ① 摘要不符 → 拒绝（防伪造重放；无论是否已结算，都不能用旧 ID 执行新内容）；
        //   ② 已结算（DONE）→ **永远**回放已存回执，绝不以"超时"删除已完成记录；
        //   ③ 仅当仍是 RUNNING 才谈"卡住"（活性）；
        //   ④ 其余按"进行中"处理。
        // 早前把超时判定放在最前，会把 10 分钟前的**成功回执**删掉并报 STALE_RETRY，
        // 页面因此丢失真实完成结果（AC18/AC19 回归）。
        if (!requestSha.equals(existing.getRequestSha256()))
        {
            throw CmpException.conflict(OPERATION_ID_REUSED,
                    "同一 operationId 携带了不同的请求内容，拒绝执行（请使用新的 operationId）");
        }
        if (existing.isDone())
        {
            // 已结算 = 已写入过正式值。**任何情况下都不得删除该登记**：
            //   - 回执可解析 → 原样回放；
            //   - 回执损坏（复核 BLOCKED 第 2 条）→ 明确返回"待核对"，既不重放、也不重跑、更不删除。
            //     删除会让客户端失去"这笔已执行"的唯一凭证，重发就会真的再写一遍。
            ObjectNode stored = parseStoredReceipt(existing.getResultJson());
            if (stored != null)
            {
                stored.put("replayed", true);
                return stored;
            }
            log.error("CMP 填充操作回执损坏，保留登记待人工核对 document={} operation={}",
                    existing.getDocumentId(), operationId);
            return receiptCorruptResponse(operationId, requested, targets);
        }
        // 显式要求仍是 RUNNING 才谈"卡住"：避免未来新增状态被误判为可重跑
        if (CmpFillOperation.STATE_RUNNING.equals(existing.getState())
                && existing.getUpdatedAt() != null
                && System.currentTimeMillis() - existing.getUpdatedAt().getTime() > STALE_RUNNING_MILLIS)
        {
            // 条件删除（复核 BLOCKED 第五轮）：只在"仍是读取时那一条"时删，
            // 期间被他人结算（DONE）或重新登记（摘要/时间变了）都删不动。
            int removed = operationMapper.deleteIfStaleRunning(operationId,
                    existing.getClaimToken(), existing.getUpdatedAt());
            if (removed == 1)
            {
                throw new CmpException(409, "OPERATION_STALE_RETRY",
                        "上一次同编号操作已超时未结算，本次已重新开始（请以本次回执为准）");
            }
            // 删除未命中：说明状态已变，重新读取后按新状态处理（不得假定已清理）
            CmpFillOperation fresh = operationMapper.selectByOperationId(operationId);
            if (fresh == null)
            {
                // 恰好被他人清理：本次可立即按新操作执行
                throw new CmpException(409, "OPERATION_STALE_RETRY",
                        "上一次同编号操作已被清理，本次已重新开始（请以本次回执为准）");
            }
            if (fresh.isDone())
            {
                // 重读后**从摘要校验重新判定**（复核 BLOCKED 第六轮）：
                // 期间可能已是他人的另一次操作，直接回放会把别人的结果当成自己的。
                if (!requestSha.equals(fresh.getRequestSha256()))
                {
                    throw CmpException.conflict(OPERATION_ID_REUSED,
                            "同一 operationId 已被另一次不同内容的操作登记，拒绝执行（请使用新的 operationId）");
                }
                ObjectNode stored = parseStoredReceipt(fresh.getResultJson());
                if (stored != null)
                {
                    stored.put("replayed", true);
                    return stored;
                }
                return receiptCorruptResponse(operationId, requested, targets);
            }
            // 仍是 RUNNING（含他人以同内容重新登记）：不得删除、不得结算，按"进行中"处理

            existing = fresh;      // 仍是 RUNNING（或已重新登记）：落到下面的"进行中"分支
        }
        // 进行中：逐项 UNKNOWN + 提示稍后核对
        ObjectNode response = CanonicalJson.obj();
        response.put("operationId", operationId);
        response.put("committed", false);
        response.set("resultIdentity", CmpFillWorkspaceService.identityJson(requested));
        ArrayNode items = response.putArray("items");
        for (JsonNode target : targets)
        {
            items.add(CmpFillWorkspaceWriter.abortedItem(
                    target.path("propertyId").asText(""), target.path("action").asText("SET"),
                    "OPERATION_IN_PROGRESS", "同一操作仍在执行，请稍后用同一 operationId 核对"));
        }
        response.set("summary", summaryOf(items));
        ObjectNode aborted = response.putObject("aborted");
        aborted.put("errorCode", "OPERATION_IN_PROGRESS");
        aborted.put("message", "同一操作仍在执行");
        response.put("replayed", true);
        return response;
    }

    /** 解析已存回执；无法解析返回 null（损坏）。 */
    private static ObjectNode parseStoredReceipt(String json)
    {
        if (json == null || json.trim().isEmpty())
        {
            return null;
        }
        try
        {
            JsonNode node = CanonicalJson.parseObject(json);
            return node instanceof ObjectNode ? (ObjectNode) node : null;
        }
        catch (Exception e)
        {
            return null;
        }
    }

    /**
     * 回执损坏时的响应：明确告知"已执行但回执不可读"，要求人工核对。
     *
     * <p>不重放（没有可信内容）、不重跑（会重复写入）、不删除登记（那是唯一凭证）。
     * 逐项报 {@code UNKNOWN} + {@code OPERATION_RECEIPT_CORRUPT}。</p>
     */
    private ObjectNode receiptCorruptResponse(String operationId, ResultIdentity requested, JsonNode targets)
    {
        ObjectNode response = CanonicalJson.obj();
        response.put("operationId", operationId);
        response.put("committed", false);
        response.set("resultIdentity", CmpFillWorkspaceService.identityJson(requested));
        ArrayNode items = response.putArray("items");
        for (JsonNode target : targets)
        {
            items.add(CmpFillWorkspaceWriter.abortedItem(
                    target.path("propertyId").asText(""), target.path("action").asText("SET"),
                    "OPERATION_RECEIPT_CORRUPT",
                    "该操作已执行但回执损坏，结果需人工核对（请不要换新编号重发，以免重复写入）"));
        }
        response.set("summary", summaryOf(items));
        ObjectNode aborted = response.putObject("aborted");
        aborted.put("errorCode", "OPERATION_RECEIPT_CORRUPT");
        aborted.put("message", "该操作已执行但回执损坏，结果需人工核对");
        return response;
    }

    private ObjectNode execute(String documentId, String operationId, String claimToken,
                               ResultIdentity requested, JsonNode targets)
            throws CmpException, CmpFillWorkspaceWriter.ResultDriftException
    {
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        ResultIdentity authoritative = CmpFillWorkspaceService.identityOf(verified);
        if (!CmpFillWorkspaceWriter.sameIdentity(requested, authoritative))
        {
            // 与锁内检查同义，提前失败可避免无谓装配
            throw new CmpFillWorkspaceWriter.ResultDriftException(
                    CmpPropertyValueService.RESULT_VERSION_CONFLICT,
                    "结果版本已变化，整批停止写入（请刷新整体结果后重试）");
        }
        ObjectNode structure = verified.getStructure();
        List<CmpFillWorkspaceWriter.Plan> plans = buildPlans(documentId, verified, targets);
        // 占用/覆盖在写事务的**文档锁内**由 writer 重算（复核 BLOCKED 第 3 条）；
        // 回执也在同一事务内持久化（复核 BLOCKED 第四轮）——本方法不再单独写回执。
        return writer.runBatch(documentId, operationId, claimToken, requested, plans, structure);
    }

    /** 逐目标校验 + 装配（事务外，慢速读取已完成）。 */
    private List<CmpFillWorkspaceWriter.Plan> buildPlans(String documentId,
                                                         CmpResultService.VerifiedResult verified,
                                                         JsonNode targets)
    {
        Map<String, JsonNode> sectionById = new HashMap<>();
        for (JsonNode section : verified.getStructure().path("sections"))
        {
            sectionById.put(section.path("sectionId").asText(), section);
        }
        // 同一 propertyId 重复出现 → 每个出现都判 MALFORMED（不猜哪个为准）
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (JsonNode target : targets)
        {
            String pid = target.path("propertyId").asText("");
            Integer n = counts.get(pid);
            counts.put(pid, n == null ? 1 : n + 1);
        }

        List<CmpFillWorkspaceWriter.Plan> plans = new ArrayList<>();
        for (JsonNode target : targets)
        {
            String pid = target.path("propertyId").asText("");
            String action = target.path("action").asText("");
            if ("SET".equals(action) == false && "CLEAR".equals(action) == false)
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action.isEmpty() ? "SET" : action,
                        FILL_TARGET_MALFORMED, "action 只能是 SET 或 CLEAR"));
                continue;
            }
            if (counts.get(pid) != null && counts.get(pid) > 1)
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action,
                        FILL_TARGET_MALFORMED, "同一目标在本次请求中重复出现"));
                continue;
            }
            JsonNode catalogTarget;
            try
            {
                // V1.1 §3.1：写入目标只能是大类；小类 → FILL_TARGET_NOT_GROUP（逐项 FAILED，不写入）
                catalogTarget = catalog.requireWritableFillTarget(pid);
            }
            catch (CmpException e)
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action,
                        e.getErrorCode(), e.getMessage()));
                continue;
            }
            Integer expectedVersion = target.path("expectedVersion").isNumber()
                    ? Integer.valueOf(target.path("expectedVersion").asInt()) : null;
            boolean shared = target.path("sharedReferences").asBoolean(false);

            if ("CLEAR".equals(action))
            {
                plans.add(CmpFillWorkspaceWriter.Plan.clear(pid, expectedVersion,
                        target.path("reason").asText("")));
                continue;
            }

            List<String> sectionIds = new ArrayList<>();
            for (JsonNode sid : target.path("sectionIds"))
            {
                sectionIds.add(sid.asText());
            }
            if (sectionIds.isEmpty())
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action,
                        "MISSING_SECTION_IDS", "SET 必须提供 sectionIds"));
                continue;
            }
            boolean includeDescendants = target.path("includeDescendants").asBoolean(true);
            Set<String> resolved = new LinkedHashSet<>(sectionIds);
            String unknownSection = null;
            for (String sid : sectionIds)
            {
                if (!sectionById.containsKey(sid))
                {
                    unknownSection = sid;
                    break;
                }
            }
            if (unknownSection != null)
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action,
                        "UNKNOWN_SECTION", "章节不存在: " + unknownSection));
                continue;
            }
            if (includeDescendants)
            {
                Deque<String> queue = new ArrayDeque<>(sectionIds);
                while (!queue.isEmpty())
                {
                    String parent = queue.poll();
                    for (JsonNode section : verified.getStructure().path("sections"))
                    {
                        if (parent.equals(section.path("parentId").asText(null)))
                        {
                            String child = section.path("sectionId").asText();
                            if (resolved.add(child))
                            {
                                queue.offer(child);
                            }
                        }
                    }
                }
            }
            ObjectNode value = assembleValue(documentId, catalogTarget, verified.getStructure(),
                    sectionIds, resolved, includeDescendants,
                    CmpFillWorkspaceService.identityOf(verified));
            if (value.path("items").size() == 0)
            {
                plans.add(CmpFillWorkspaceWriter.Plan.invalid(pid, action,
                        "EMPTY_SOURCE", "所选章节展开后没有可保存内容"));
                continue;
            }
            Set<String> blocks = new LinkedHashSet<>();
            for (JsonNode item : value.path("items"))
            {
                blocks.add(item.path("blockId").asText());
            }
            plans.add(CmpFillWorkspaceWriter.Plan.set(pid, expectedVersion, shared, value, blocks));
        }
        return plans;
    }

    /** 服务端装配 v3 值：正文/表格/图片只从已核验结构取，前端内容一律不采信。 */
    private ObjectNode assembleValue(String documentId, JsonNode target, ObjectNode structure,
                                     List<String> sectionIds, Set<String> resolved,
                                     boolean includeDescendants, ResultIdentity identity)
    {
        Map<String, JsonNode> sectionById = new LinkedHashMap<>();
        List<String> resolvedSorted = new ArrayList<>(resolved);
        for (JsonNode section : structure.path("sections"))
        {
            sectionById.put(section.path("sectionId").asText(), section);
        }
        resolvedSorted.sort(Comparator.comparingInt(s -> sectionById.get(s).path("order").asInt(0)));

        Map<String, JsonNode> blockById = new HashMap<>();
        for (JsonNode block : structure.path("blocks"))
        {
            blockById.put(block.path("blockId").asText(), block);
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String sid : resolvedSorted)
        {
            JsonNode section = sectionById.get(sid);
            if (section == null)
            {
                continue;
            }
            for (JsonNode blockId : section.path("directBlockIds"))
            {
                if (blockById.containsKey(blockId.asText()))
                {
                    seen.add(blockId.asText());     // 只收实块（与覆盖分母同口径）
                }
            }
        }
        List<JsonNode> ordered = new ArrayList<>();
        for (String blockId : seen)
        {
            ordered.add(blockById.get(blockId));
        }
        ordered.sort(Comparator.comparingInt(b -> b.path("order").asInt(0)));

        ObjectNode value = CanonicalJson.obj();
        value.put("schemaVersion", CmpValueSchemas.V3);
        value.put("businessObjectId", documentId);
        value.put("propertyId", target.path("propertyId").asText());
        value.put("targetKind", target.path("targetKind").asText());
        value.put("documentId", documentId);
        value.set("requirement", catalog.fillTargetSnapshot(target.path("propertyId").asText()));
        value.set("result", identityOfValue(identity));
        ObjectNode selection = CanonicalJson.obj();
        ArrayNode rawSectionIds = selection.putArray("sectionIds");
        for (String sid : sectionIds)
        {
            rawSectionIds.add(sid);
        }
        ArrayNode resolvedIds = selection.putArray("resolvedSectionIds");
        for (String sid : resolvedSorted)
        {
            resolvedIds.add(sid);
        }
        selection.put("includeDescendants", includeDescendants);
        value.set("selection", selection);
        ArrayNode items = value.putArray("items");
        for (JsonNode block : ordered)
        {
            ObjectNode item = items.addObject();
            String type = block.path("type").asText();
            item.put("blockId", block.path("blockId").asText());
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
            }
        }
        ArrayNode warnings = value.putArray("warnings");
        for (JsonNode warning : structure.path("warnings"))
        {
            String sid = warning.path("sectionId").asText(null);
            if (sid == null || resolved.contains(sid))
            {
                warnings.add(warning);
            }
        }
        return value;
    }

    /** 值内的 result 字段：来源结果身份（供回查与 stale 判定），不含 cmpJobId。 */
    private static ObjectNode identityOfValue(ResultIdentity identity)
    {
        ObjectNode out = CanonicalJson.obj();
        out.put("jobId", identity.getJobId());
        out.put("attemptNo", identity.getAttemptNo());
        out.put("manifestSha256", identity.getManifestSha256());
        return out;
    }

    private ObjectNode abortedResponse(String operationId, ResultIdentity requested, JsonNode targets,
                                       String errorCode, String message)
    {
        ObjectNode response = CanonicalJson.obj();
        response.put("operationId", operationId);
        response.put("committed", false);
        response.set("resultIdentity", CmpFillWorkspaceService.identityJson(requested));
        ArrayNode items = response.putArray("items");
        for (JsonNode target : targets)
        {
            items.add(CmpFillWorkspaceWriter.abortedItem(
                    target.path("propertyId").asText(""), target.path("action").asText("SET"),
                    errorCode, message));
        }
        response.set("summary", summaryOf(items));
        ObjectNode aborted = response.putObject("aborted");
        aborted.put("errorCode", errorCode);
        aborted.put("message", message);
        return response;
    }

    private static ObjectNode summaryOf(ArrayNode items)
    {
        ObjectNode summary = CanonicalJson.obj();
        String[] states = {"SAVED", "UNCHANGED", "CONFLICT", "FAILED", "UNKNOWN"};
        for (String state : states)
        {
            summary.put(state, 0);
        }
        for (JsonNode item : items)
        {
            String status = item.path("status").asText("");
            if (summary.has(status))
            {
                summary.put(status, summary.path(status).asInt(0) + 1);
            }
        }
        return summary;
    }

    private static ResultIdentity readIdentity(JsonNode node)
    {
        ResultIdentity identity = new ResultIdentity();
        if (node == null || node.isMissingNode() || node.isNull())
        {
            return identity;
        }
        identity.setCmpJobId(node.path("cmpJobId").asText(null));
        identity.setJobId(node.path("jobId").asText(null));
        identity.setAttemptNo(node.path("attemptNo").isNumber()
                ? Integer.valueOf(node.path("attemptNo").asInt()) : null);
        identity.setManifestSha256(node.path("manifestSha256").asText(null));
        return identity;
    }
}
