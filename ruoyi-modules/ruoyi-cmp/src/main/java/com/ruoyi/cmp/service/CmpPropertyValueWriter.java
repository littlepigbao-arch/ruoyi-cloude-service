package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.dto.PropertyValueRequest;
import com.ruoyi.cmp.dto.PropertyValueView;
import com.ruoyi.cmp.dto.ResultIdentity;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.mapper.CmpPropertyValueMapper;
import com.ruoyi.cmp.util.CanonicalJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 属性值**写事务边界**（TASK-CMP-ITEMS-01 §4.4 / 复核 P1-1）。
 *
 * 独立 Bean 的意义：`save()` 内部直接调用同类方法不会经过 Spring 事务代理，
 * 导致 `FOR UPDATE`、`MAX(version_no)`、`INSERT` 不在同一事务中。把写路径放在这里，
 * 由 {@link CmpPropertyValueService} **跨 Bean 调用**，事务拦截器才会生效。
 *
 * 复核 .cir2 P2-1：本类**不持有** {@link CmpResultService}（也无对象存储依赖），
 * 锁内只做数据库行读取与身份比对；manifest/structure/资产的全量字节核验
 * 全部在调用方 `save()` 的事务外完成。依赖层面排除锁内网络读取的可能。
 *
 * @author ruoyi
 */
@Service
public class CmpPropertyValueWriter
{
    private static final Logger log = LoggerFactory.getLogger(CmpPropertyValueWriter.class);

    private final CmpDocumentMapper documentMapper;
    private final CmpParseJobMapper parseJobMapper;
    private final CmpPropertyValueMapper propertyValueMapper;
    /** 占用计算（纯数据库读取，可在锁内安全调用）。 */
    private final CmpRequirementUsageService usageService;

    public CmpPropertyValueWriter(CmpDocumentMapper documentMapper,
                                  CmpParseJobMapper parseJobMapper,
                                  CmpPropertyValueMapper propertyValueMapper,
                                  CmpRequirementUsageService usageService)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
        this.usageService = usageService;
    }

    /**
     * 锁文档行 → 同事务内取最大版本 → 插入 → 提交。
     *
     * 复核 .cir2 P2-1：进入写事务后**只在数据库内**重新读取权威当前任务行，
     * 并与事务外已完成字节核验的身份、前端携带的身份三方比对；三者一致才分配版本。
     * 不再次下载 manifest/structure/资产——慢速对象读取仍全部在事务外
     * （{@link CmpPropertyValueService#save} 的 assemble 阶段），文档锁只覆盖
     * 有界的数据库行读取。
     *
     * @param verified 调用方事务外已全量字节核验的结果（只取其中的任务行身份）
     */
    @Transactional(rollbackFor = Exception.class)
    public PropertyValueView writeVersion(String documentId, PropertyValueRequest request,
                                          ObjectNode value,
                                          CmpResultService.VerifiedResult verified) throws CmpException
    {
        // ① 锁定文档行（同一事务/连接）
        CmpDocument locked = documentMapper.selectByDocumentIdForUpdate(documentId);
        if (locked == null)
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        // ② 锁内权威身份 = 数据库当前任务行（仅一次行读取，无网络 I/O）
        CmpParseJob current = parseJobMapper.selectLatestByDocumentId(documentId);
        if (current == null)
        {
            throw CmpException.conflict(CmpResultService.NOT_READY, "尚未提交解析任务");
        }
        String blockReason = currentNativeBlockReason(current);
        if (blockReason != null)
        {
            log.warn("CMP 写事务内当前任务不可用 document={} state={}", documentId, current.getNativeState());
            throw CmpException.conflict(blockReason,
                    CmpResultService.UNAVAILABLE.equals(blockReason)
                            ? "任务未成功（" + current.getNativeState() + "）"
                            : "任务尚未成功（" + current.getNativeState() + "）");
        }

        String currentJobId = current.getResultRefJobId();
        Integer currentAttempt = current.getResultRefAttemptNo();
        String currentManifest = current.getResultManifestSha256();

        // ③a 锁内权威身份必须与事务外已字节核验的身份一致：
        //     不一致说明锁等待期间结果被替换，事务外核验的是旧结果 → 409
        ResultIdentity verifiedIdentity = identityOf(verified == null ? null : verified.getJob());
        if (!identityMatches(currentJobId, currentAttempt, currentManifest, verifiedIdentity))
        {
            log.warn("CMP 写事务内结果与事务外核验身份不符 document={} 当前={}/{} 事务外={}",
                    documentId, currentJobId, currentAttempt,
                    verifiedIdentity == null ? "null" : verifiedIdentity.getJobId());
            throw CmpException.conflict(CmpPropertyValueService.RESULT_VERSION_CONFLICT,
                    "结果版本已变化，请重新加载后再保存");
        }
        // ③b 锁内权威身份必须与前端携带身份一致（§5：不静默换新内容）
        ResultIdentity identity = request.getResultIdentity();
        if (!identityMatches(currentJobId, currentAttempt, currentManifest, identity))
        {
            log.warn("CMP 写事务内结果版本冲突 document={} 前端={} 当前={}/{}", documentId,
                    identity == null ? "null" : identity.getJobId(), currentJobId, currentAttempt);
            throw CmpException.conflict(CmpPropertyValueService.RESULT_VERSION_CONFLICT,
                    "结果版本已变化，请重新加载后再保存");
        }

        // ③c 锁内占用校验（TASK-CMP-UX-IMPORT-02 §5.3）：
        //     查询该文档**同结果版本**的已用块（纯数据库，不触 MinIO），与本次候选块求交集。
        //     任一交集即整笔拒绝：不插入、不消耗版本、不改历史。前端灰显只是辅助，
        //     以这里为准，两名操作者同时看到可用也不能同时保存成功。
        //     占用不可核验（损坏行）时同样拒绝，绝不当作"无占用"继续。
        ResultIdentity usageIdentity = new ResultIdentity();
        usageIdentity.setJobId(currentJobId);
        usageIdentity.setAttemptNo(currentAttempt);
        usageIdentity.setManifestSha256(currentManifest);
        CmpRequirementUsageService.Usage usage =
                usageService.computeUsage(documentId, usageIdentity);
        // 复核 .cux2 P1-1：写入必须要求**完整且可核验**的占用结论。
        // 截断（truncated）意味着集合不完整，若据此放行，截断点之后的历史已用块
        // 会被误当空闲而重复保存——因此与"不可核验"同等拒绝，且零插入。
        if (!usage.isUsableForWrite())
        {
            log.warn("CMP 占用结论不完整/不可核验，拒绝保存 document={} verifiable={} truncated={} detail={}",
                    documentId, usage.isVerifiable(), usage.isTruncated(), usage.getProblemDetail());
            throw CmpException.conflict(CmpRequirementUsageService.USAGE_NOT_VERIFIABLE,
                    "占用状态无法完整核对，暂不能保存：" + usage.getProblemDetail());
        }
        List<String> conflicts = usage.intersect(candidateBlockIdsOf(value));
        // 既有不变量（保留）：同条目同内容再次保存 → 409，不产生重复版本
        // （CmpRequirementUsageTest.testSameItemSameContentRejected 钉死）。
        // FW04 仅新增"显式共享"与"版本检查"，不改这条语义：
        // 工作台入口对同内容改用 UNCHANGED 回执，两者都保证不产生重复版本。
        if (!request.isSharedReferences() && !conflicts.isEmpty())
        {
            log.warn("CMP 候选内容已被占用，拒绝保存 document={} property={} conflicts={}",
                    documentId, request.getPropertyId(), conflicts);
            throw CmpException.conflict(CmpRequirementUsageService.CONTENT_ALREADY_ASSIGNED,
                    "所选内容已被其他条目使用：" + String.join(", ", conflicts),
                    conflictPayload(usage, conflicts));
        }

        // ④ 同事务内分配版本
        int latestVersion = propertyValueMapper.selectMaxVersion(
                request.getBusinessObjectId(), request.getPropertyId());
        // FW04（任务书 §4.4）：旧面板保存与工作台**同一含义**——
        //   ① 携带 expectedVersion 时必须等于最新版本（不落后、不超越）；
        //   ② 共享模式（sharedReferences=true）下同内容重复保存返回原行，不产生重复版本。
        // 未携带 expectedVersion 时保持既有行为（旧前端无该字段，不强制），
        // 这是对契约 §5.4 的**有意偏离**，已在交付说明登记。
        if (request.getExpectedVersion() != null
                && request.getExpectedVersion().intValue() != latestVersion)
        {
            throw CmpException.conflict("FILL_VERSION_CONFLICT",
                    "该目标已被修改，请刷新后重试（期望版本 " + request.getExpectedVersion()
                            + "，当前 " + latestVersion + "）");
        }
        if (request.isSharedReferences())
        {
            String hash = CanonicalJson.canonicalJsonSha256(value);
            for (CmpPropertyValue previous : propertyValueMapper.selectVersions(
                    request.getBusinessObjectId(), request.getPropertyId()))
            {
                if (previous.getVersionNo() != null
                        && previous.getVersionNo().intValue() == latestVersion
                        && documentId.equals(previous.getDocumentId())
                        && !previous.isClearedRow()
                        && hash.equals(previous.getValueSha256()))
                {
                    return CmpPropertyValueService.toView(previous);
                }
            }
        }
        int nextVersion = latestVersion + 1;

        CmpPropertyValue row = new CmpPropertyValue();
        row.setBusinessObjectId(request.getBusinessObjectId());
        row.setPropertyId(request.getPropertyId());
        row.setDocumentId(documentId);
        row.setResultRefJobId(currentJobId);
        row.setResultRefAttemptNo(currentAttempt);
        row.setManifestSha256(currentManifest);
        row.setSectionIdsJson(CanonicalJson.canonical(
                value.path("selection").path("resolvedSectionIds")));
        row.setIncludeDescendants(request.isIncludeDescendants());
        row.setValueJson(CanonicalJson.canonical(value));
        row.setValueSha256(CanonicalJson.canonicalJsonSha256(value));
        row.setVersionNo(nextVersion);
        // FW04：清除标记以列为准；普通保存显式写 0（列 NOT NULL，不能依赖默认值）
        row.setCleared(0);
        row.setCreatedAt(new Date());
        propertyValueMapper.insert(row);
        return CmpPropertyValueService.toView(row);
    }

    /** 从待写入的 value 中取出候选 blockId 集合（服务端装配结果，非客户端输入）。 */
    private static Set<String> candidateBlockIdsOf(ObjectNode value)
    {
        Set<String> blockIds = new LinkedHashSet<>();
        if (value == null)
        {
            return blockIds;
        }
        for (JsonNode item : value.path("items"))
        {
            String blockId = item.path("blockId").asText(null);
            if (blockId != null && !blockId.isEmpty())
            {
                blockIds.add(blockId);
            }
        }
        return blockIds;
    }

    /** 冲突响应体：冲突块 + 所有者（条目与历史值标识），供页面定位与刷新。 */
    private static ObjectNode conflictPayload(CmpRequirementUsageService.Usage usage,
                                              List<String> conflicts)
    {
        ObjectNode root = CanonicalJson.obj();
        ArrayNode arr = root.putArray("conflicts");
        for (String blockId : conflicts)
        {
            ObjectNode item = arr.addObject();
            item.put("blockId", blockId);
            ArrayNode props = item.putArray("propertyIds");
            usage.propertyIdsOf(blockId).forEach(props::add);
            ArrayNode values = item.putArray("valueIds");
            usage.valueIdsOf(blockId).forEach(values::add);
        }
        return root;
    }

    /** 任务行的身份三元组（jobId/attemptNo/manifestSha256）。 */
    private static ResultIdentity identityOf(CmpParseJob job)
    {
        if (job == null)
        {
            return null;
        }
        ResultIdentity identity = new ResultIdentity();
        identity.setJobId(job.getResultRefJobId());
        identity.setAttemptNo(job.getResultRefAttemptNo());
        identity.setManifestSha256(job.getResultManifestSha256());
        return identity;
    }

    /** 身份三元组全等比对（manifestSha 忽略大小写；缺任一字段即不匹配）。 */
    private static boolean identityMatches(String jobId, Integer attemptNo, String manifestSha,
                                           ResultIdentity identity)
    {
        return identity != null
                && jobId != null
                && jobId.equals(identity.getJobId())
                && attemptNo != null
                && attemptNo.equals(identity.getAttemptNo())
                && manifestSha != null
                && manifestSha.equalsIgnoreCase(identity.getManifestSha256());
    }

    /** 未成功任务的拒因（UNAVAILABLE=终态失败；NOT_READY=仍在途中）。 */
    private static String currentNativeBlockReason(CmpParseJob job)
    {
        if ("FAILED".equals(job.getNativeState()) || "CANCELLED".equals(job.getNativeState()))
        {
            return CmpResultService.UNAVAILABLE;
        }
        if (!"SUCCEEDED".equals(job.getNativeState()))
        {
            return CmpResultService.NOT_READY;
        }
        return null;
    }
}
