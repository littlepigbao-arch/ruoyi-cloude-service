package com.ruoyi.cmp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.domain.CmpParseJob;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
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
}
