package com.ruoyi.cmp.service;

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

    public CmpPropertyValueWriter(CmpDocumentMapper documentMapper,
                                  CmpParseJobMapper parseJobMapper,
                                  CmpPropertyValueMapper propertyValueMapper)
    {
        this.documentMapper = documentMapper;
        this.parseJobMapper = parseJobMapper;
        this.propertyValueMapper = propertyValueMapper;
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

        // ④ 同事务内分配版本
        int nextVersion = propertyValueMapper.selectMaxVersion(
                request.getBusinessObjectId(), request.getPropertyId()) + 1;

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
        row.setCreatedAt(new Date());
        propertyValueMapper.insert(row);
        return CmpPropertyValueService.toView(row);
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
