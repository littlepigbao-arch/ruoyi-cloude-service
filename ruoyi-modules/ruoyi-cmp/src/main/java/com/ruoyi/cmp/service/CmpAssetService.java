package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.domain.CmpPropertyValue;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.mapper.CmpParseJobMapper;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.util.RangeSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 资产/源文件服务（A8/A9）
 *
 * assetId 仅服务端解析为 manifest 资产 objectKey；不接受任意 URL/桶/键。
 *
 * @author ruoyi
 */
@Service
public class CmpAssetService
{
    private static final Logger log = LoggerFactory.getLogger(CmpAssetService.class);

    /** 带范围的文件应答 */
    public static final class FileBytes
    {
        private final int httpStatus;
        private final byte[] body;
        private final long totalSize;
        private final long rangeStart;
        private final long rangeEnd;

        public FileBytes(int httpStatus, byte[] body, long totalSize, long rangeStart, long rangeEnd)
        {
            this.httpStatus = httpStatus;
            this.body = body;
            this.totalSize = totalSize;
            this.rangeStart = rangeStart;
            this.rangeEnd = rangeEnd;
        }

        public int getHttpStatus()
        {
            return httpStatus;
        }

        public byte[] getBody()
        {
            return body;
        }

        public long getTotalSize()
        {
            return totalSize;
        }

        public long getRangeStart()
        {
            return rangeStart;
        }

        public long getRangeEnd()
        {
            return rangeEnd;
        }

        public boolean isPartial()
        {
            return httpStatus == HttpStatus.PARTIAL_CONTENT.value();
        }
    }

    private final CmpDocumentMapper documentMapper;
    private final CmpResultService resultService;
    private final ObjectStorage storage;
    private final CmpProperties props;

    /** 历史版本定位（按 valueId 取行并校验 documentId）。 */
    private CmpRequirementOverviewService overviewService;

    /** 历史资产需按保存的 manifest 摘要回到对应任务（不取"最新任务"）。 */
    private CmpParseJobMapper parseJobMapper;

    @org.springframework.beans.factory.annotation.Autowired
    public void setHistoryDependencies(CmpRequirementOverviewService overviewService,
                                       CmpParseJobMapper parseJobMapper)
    {
        this.overviewService = overviewService;
        this.parseJobMapper = parseJobMapper;
    }

    public CmpAssetService(CmpDocumentMapper documentMapper, CmpResultService resultService,
                           ObjectStorage storage, CmpProperties props)
    {
        this.documentMapper = documentMapper;
        this.resultService = resultService;
        this.storage = storage;
        this.props = props;
    }

    /**
     * A8 资产字节：manifest 核验 → assetId 查 manifest 资产 → 有界读取
     */
    public FileBytes asset(String documentId, String assetId) throws CmpException
    {
        if (assetId == null || assetId.trim().isEmpty())
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在");
        }
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        JsonNode manifest = verified.getManifest();

        JsonNode target = null;
        for (JsonNode asset : manifest.path("assets"))
        {
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                target = asset;
                break;
            }
        }
        if (target == null)
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在: " + assetId);
        }
        String bucket = target.path("bucket").asText(props.getBuckets().getAssets());
        String key = target.path("objectKey").asText(null);
        try
        {
            byte[] bytes = storage.readAll(bucket, key, props.getResult().getMaxAssetBytes());
            // R3 修复：资产必须实物核验——对象存在、大小与哈希与 manifest 声明一致。
            // 原先只比较 objectKey 是否在清单中，字节被替换或对象缺失仍会原样返回。
            resultService.requireAssetMatchesManifest(target, bucket, key, bytes);
            return new FileBytes(HttpStatus.OK.value(), bytes, bytes.length, -1, -1);
        }
        catch (Exception e)
        {
            log.warn("CMP 资产读取失败 documentId={} assetId={}", documentId, assetId, e);
            throw CmpException.conflict(CmpResultService.INTEGRITY, "资产读取失败");
        }
    }

    /**
     * A9 源文件字节（HTTP Range：200/206；非法区间 416）
     */
    public FileBytes source(String documentId, String rangeHeader) throws CmpException
    {
        CmpDocument document = documentMapper.selectByDocumentId(documentId);
        if (document == null || !CmpUploadService.STATUS_STORED.equals(document.getUploadStatus()))
        {
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "文档不存在");
        }
        String bucket = document.getSourceBucket();
        String key = document.getSourceObjectKey();
        long size;
        try
        {
            size = storage.stat(bucket, key).getSizeBytes();
        }
        catch (Exception e)
        {
            log.warn("CMP 源文件缺失 documentId={}", documentId, e);
            throw CmpException.notFound("DOCUMENT_NOT_FOUND", "源文件不存在");
        }

        RangeSpec range = RangeSpec.parse(rangeHeader, size);
        if (range.getStatus() == RangeSpec.INVALID)
        {
            throw new CmpException(416, "RANGE_NOT_SATISFIABLE", "非法 Range 请求");
        }
        try
        {
            if (range.getStatus() == RangeSpec.ABSENT)
            {
                byte[] bytes = storage.readRange(bucket, key, 0, size - 1);
                return new FileBytes(HttpStatus.OK.value(), bytes, size, -1, -1);
            }
            byte[] bytes = storage.readRange(bucket, key, range.getStart(), range.getEnd());
            return new FileBytes(HttpStatus.PARTIAL_CONTENT.value(), bytes, size, range.getStart(), range.getEnd());
        }
        catch (Exception e)
        {
            log.warn("CMP 源文件读取失败 documentId={}", documentId, e);
            throw new CmpException(502, "SOURCE_READ_FAILED", "源文件读取失败");
        }
    }

    /**
     * 资产 Content-Type（按 manifest 资产键扩展名）
     */
    public String assetContentType(String documentId, String assetId) throws CmpException
    {
        CmpResultService.VerifiedResult verified = resultService.requireVerified(documentId);
        for (JsonNode asset : verified.getManifest().path("assets"))
        {
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                return contentTypeByKey(asset.path("objectKey").asText(""));
            }
        }
        return "application/octet-stream";
    }

    public static String contentTypeByKey(String objectKey)
    {
        String lower = objectKey == null ? "" : objectKey.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png"))
        {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
        {
            return "image/jpeg";
        }
        if (lower.endsWith(".pdf"))
        {
            return "application/pdf";
        }
        if (lower.endsWith(".json"))
        {
            return "application/json";
        }
        return "application/octet-stream";
    }

    /**
     * 历史资产（TASK-CMP-ITEMS-01 §7）：读取**该保存值版本**manifest 中的受控资产。
     *
     * 定位链：valueId → 行（documentId 全等）→ 行内 jobId/attemptNo/manifestSha256
     * → 对应 CMP 任务 → 按该任务 resultRef 核验 manifest → 取 assetId → 实物 size/sha 校验。
     *
     * 不使用"文档最新结果"，也不接受前端传入的桶/键/URL。
     */
    public FileBytes assetOfValue(String documentId, Long valueId, String assetId)
            throws CmpException
    {
        if (assetId == null || assetId.trim().isEmpty())
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在");
        }
        CmpPropertyValue row = overviewService.requireValueForAsset(documentId, valueId);

        // 按行内保存的 manifest 摘要定位对应任务；不复用"最新任务"
        CmpParseJob job = parseJobMapper.selectByManifestSha(row.getManifestSha256());
        if (job == null || !documentId.equals(job.getDocumentId()))
        {
            throw CmpException.conflict(CmpResultService.UNAVAILABLE,
                    "该版本的来源结果已不可定位");
        }
        if (!job.getResultRefJobId().equals(row.getResultRefJobId())
                || !job.getResultRefAttemptNo().equals(row.getResultRefAttemptNo()))
        {
            // 同一 manifest 摘要但身份不同 → 不混用
            throw CmpException.conflict(CmpResultService.UNAVAILABLE,
                    "该版本的来源身份与保存记录不一致");
        }

        CmpResultService.VerifiedResult verified = resultService.requireVerified(job);
        JsonNode manifest = verified.getManifest();
        JsonNode target = null;
        for (JsonNode asset : manifest.path("assets"))
        {
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                target = asset;
                break;
            }
        }
        if (target == null)
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "该版本 manifest 中无此资产: " + assetId);
        }
        String bucket = target.path("bucket").asText(props.getBuckets().getAssets());
        String key = target.path("objectKey").asText(null);
        try
        {
            byte[] bytes = storage.readAll(bucket, key, props.getResult().getMaxAssetBytes());
            // 与下载接口同一实物核验：存在 + size + sha 必须与声明一致
            resultService.requireAssetMatchesManifest(target, bucket, key, bytes);
            return new FileBytes(HttpStatus.OK.value(), bytes, bytes.length, -1, -1);
        }
        catch (CmpException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            log.warn("CMP 历史资产读取失败 valueId={} assetId={}", valueId, assetId, e);
            throw CmpException.conflict(CmpResultService.INTEGRITY, "历史资产读取失败");
        }
    }

    /**
     * 按**指定结果身份**读取资产（复核 P1-2(3)）：预览图片必须与预览正文同版本。
     *
     * 身份来自服务端预览响应；此处再次按 identity 定位任务并完整核验，
     * 绝不回落到"文档最新结果"。任一不符 → RESULT_INTEGRITY / UNAVAILABLE。
     */
    public FileBytes assetOfIdentity(String documentId, String jobId, Integer attemptNo,
                                     String manifestSha256, String assetId) throws CmpException
    {
        if (assetId == null || assetId.trim().isEmpty())
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "资产不存在");
        }
        if (jobId == null || attemptNo == null || manifestSha256 == null)
        {
            throw CmpException.unprocessable("MISSING_RESULT_IDENTITY", "缺少结果身份");
        }
        CmpParseJob job = parseJobMapper.selectByManifestSha(manifestSha256);
        if (job == null || !documentId.equals(job.getDocumentId())
                || !jobId.equals(job.getResultRefJobId())
                || !attemptNo.equals(job.getResultRefAttemptNo()))
        {
            // 身份不再对应文档的当前可定位结果 → 明确不可用，不退回最新
            throw CmpException.conflict(CmpResultService.UNAVAILABLE, "该结果版本已不可用");
        }
        CmpResultService.VerifiedResult verified = resultService.requireVerified(job);
        JsonNode manifest = verified.getManifest();
        JsonNode target = null;
        for (JsonNode asset : manifest.path("assets"))
        {
            if (assetId.equals(asset.path("assetId").asText(null)))
            {
                target = asset;
                break;
            }
        }
        if (target == null)
        {
            throw CmpException.notFound("ASSET_NOT_FOUND", "该版本 manifest 中无此资产: " + assetId);
        }
        String bucket = target.path("bucket").asText(props.getBuckets().getAssets());
        String key = target.path("objectKey").asText(null);
        try
        {
            byte[] bytes = storage.readAll(bucket, key, props.getResult().getMaxAssetBytes());
            resultService.requireAssetMatchesManifest(target, bucket, key, bytes);
            return new FileBytes(HttpStatus.OK.value(), bytes, bytes.length, -1, -1);
        }
        catch (CmpException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            log.warn("CMP 按身份读取资产失败 document={} assetId={}", documentId, assetId, e);
            throw CmpException.conflict(CmpResultService.INTEGRITY, "资产读取失败");
        }
    }
}
