package com.ruoyi.cmp.service;

import com.ruoyi.cmp.config.CmpProperties;
import com.ruoyi.cmp.domain.CmpDocument;
import com.ruoyi.cmp.dto.DocumentView;
import com.ruoyi.cmp.mapper.CmpDocumentMapper;
import com.ruoyi.cmp.storage.ObjectAlreadyExistsException;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorageException;
import com.ruoyi.cmp.util.CappedInputStream;
import com.ruoyi.cmp.util.CmpIds;
import com.ruoyi.cmp.util.HashingInputStream;
import com.ruoyi.cmp.util.IsoTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Date;
import java.util.Locale;

/**
 * 上传服务（A1）
 *
 * 流式上传：边写对象存储边累计字节数与 SHA-256；documentId 服务端生成；
 * 源键恒为 documentId/source.pdf；永不覆盖已存在对象；失败残留不删。
 *
 * @author ruoyi
 */
@Service
public class CmpUploadService
{
    private static final Logger log = LoggerFactory.getLogger(CmpUploadService.class);

    public static final String STATUS_STORED = "STORED";
    public static final String STATUS_FAILED = "FAILED";

    private final CmpDocumentMapper documentMapper;
    private final ObjectStorage storage;
    private final CmpProperties props;

    public CmpUploadService(CmpDocumentMapper documentMapper, ObjectStorage storage, CmpProperties props)
    {
        this.documentMapper = documentMapper;
        this.storage = storage;
        this.props = props;
    }

    /**
     * A1 上传
     *
     * @param file        multipart 文件字段（唯一）
     * @param displayName 可选展示名
     */
    public DocumentView upload(MultipartFile file, String displayName) throws CmpException
    {
        if (file == null || file.isEmpty())
        {
            throw CmpException.badRequest("EMPTY_FILE", "上传文件为空");
        }
        String original = file.getOriginalFilename();
        if (original == null || original.trim().isEmpty())
        {
            throw CmpException.badRequest("INVALID_FILE_NAME", "文件名为空");
        }
        String name = original.trim();
        if (name.contains("\\") || name.contains("/") || name.contains(".."))
        {
            throw CmpException.badRequest("INVALID_FILE_NAME", "非法文件名");
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf"))
        {
            throw CmpException.badRequest("NOT_PDF", "仅接受 PDF 文件");
        }
        String shown = (displayName == null || displayName.trim().isEmpty()) ? name : displayName.trim();
        if (shown.length() > 255)
        {
            throw CmpException.badRequest("INVALID_DISPLAY_NAME", "展示名超长");
        }

        String documentId = CmpIds.newDocumentId();
        String objectKey = CmpIds.sourceKey(documentId);
        String bucket = props.getBuckets().getSource();
        long maxBytes = props.getUpload().getMaxBytes();

        // 头部预检：超出上限直接拒绝（仍记录 FAILED 留痕）
        if (file.getSize() > maxBytes)
        {
            recordFailure(documentId, shown, bucket, objectKey, 0, null);
            throw new CmpException(413, "UPLOAD_TOO_LARGE", "文件超过大小限制");
        }

        HashingInputStream hashing = null;
        long received;
        String digest;
        try
        {
            InputStream raw = file.getInputStream();
            hashing = new HashingInputStream(raw);
            CappedInputStream capped = new CappedInputStream(hashing, maxBytes);
            storage.putExclusive(bucket, objectKey, capped, file.getSize());
            received = hashing.getCount();
            digest = hashing.digestHex();
        }
        catch (CappedInputStream.SizeLimitExceeded e)
        {
            // 流式超限：已写残留保留不删；size/sha 记录已接收字节的实算值
            recordFailure(documentId, shown, bucket, objectKey, count(hashing), partialDigest(hashing));
            throw new CmpException(413, "UPLOAD_TOO_LARGE", "文件超过大小限制");
        }
        catch (ObjectAlreadyExistsException e)
        {
            // 随机 documentId 理论上不会冲突；视为服务端缺陷
            log.error("CMP 源对象冲突 documentId={}", documentId, e);
            recordFailure(documentId, shown, bucket, objectKey, count(hashing), partialDigest(hashing));
            throw new CmpException(502, "SOURCE_WRITE_FAILED", "源写入失败");
        }
        catch (ObjectStorageException | IOException e)
        {
            log.warn("CMP 源写入失败 documentId={} 残留保留", documentId, e);
            recordFailure(documentId, shown, bucket, objectKey, count(hashing), partialDigest(hashing));
            throw new CmpException(502, "SOURCE_WRITE_FAILED", "源写入失败");
        }

        CmpDocument document = new CmpDocument();
        document.setDocumentId(documentId);
        document.setDisplayName(shown);
        document.setSourceBucket(bucket);
        document.setSourceObjectKey(objectKey);
        document.setSizeBytes(received);
        document.setSha256(digest);
        document.setUploadStatus(STATUS_STORED);
        document.setCreatedAt(new Date());
        documentMapper.insert(document);
        return toView(document);
    }

    private static long count(HashingInputStream hashing)
    {
        return hashing == null ? 0 : hashing.getCount();
    }

    private static String partialDigest(HashingInputStream hashing)
    {
        return hashing == null ? null : hashing.digestHex();
    }

    /**
     * 失败留痕：记录 FAILED 行（sha256/size 为已接收残留字节的实算值），不删除对象残留
     */
    private void recordFailure(String documentId, String displayName, String bucket, String objectKey,
                               long received, String digest)
    {
        try
        {
            CmpDocument failed = new CmpDocument();
            failed.setDocumentId(documentId);
            failed.setDisplayName(displayName);
            failed.setSourceBucket(bucket);
            failed.setSourceObjectKey(objectKey);
            failed.setSizeBytes(Math.max(received, 0));
            failed.setSha256(digest != null ? digest : CmpIds.sha256Hex(new byte[0]));
            failed.setUploadStatus(STATUS_FAILED);
            failed.setCreatedAt(new Date());
            documentMapper.insert(failed);
        }
        catch (Exception e)
        {
            log.error("CMP 失败留痕写入数据库失败 documentId={}", documentId, e);
        }
    }

    public static DocumentView toView(CmpDocument document)
    {
        return new DocumentView(
                document.getDocumentId(),
                document.getDisplayName(),
                document.getSourceBucket(),
                document.getSourceObjectKey(),
                document.getSizeBytes(),
                document.getSha256(),
                document.getUploadStatus(),
                IsoTime.format(document.getCreatedAt()));
    }
}
