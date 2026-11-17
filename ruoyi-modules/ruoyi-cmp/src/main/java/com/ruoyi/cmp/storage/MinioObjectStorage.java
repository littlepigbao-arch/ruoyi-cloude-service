package com.ruoyi.cmp.storage;

import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * MinIO 对象存储实现（S3 兼容）
 *
 * 独占创建：先 statObject 预检，再携带 If-None-Match: * 写入（MinIO 支持 S3 条件写），
 * 服务端拒绝时映射为 ObjectAlreadyExistsException。失败残留不删（契约约定）。
 *
 * 注意：本批离线构建不连接任何真实端点；端点与凭据由环境变量注入。
 *
 * @author ruoyi
 */
public class MinioObjectStorage implements ObjectStorage
{
    /** S3 条件写头：仅当对象不存在时创建 */
    private static final String IF_NONE_MATCH = "If-None-Match";

    private final MinioClient client;

    public MinioObjectStorage(MinioClient client)
    {
        this.client = client;
    }

    @Override
    public void putExclusive(String bucket, String objectKey, InputStream data, long sizeBytes)
            throws ObjectStorageException
    {
        try
        {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build());
            throw new ObjectAlreadyExistsException("对象已存在: " + bucket + "/" + objectKey);
        }
        catch (ErrorResponseException e)
        {
            // NoSuchKey / NoSuchObject 视为不存在，继续写入；其余错误向外抛
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if (!"NoSuchKey".equals(code) && !"NoSuchObject".equals(code))
            {
                throw new ObjectStorageException("MinIO 预检失败: " + code, e);
            }
        }
        catch (ObjectStorageException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            throw new ObjectStorageException("MinIO 预检失败", e);
        }

        try
        {
            Map<String, String> headers = new HashMap<>();
            headers.put(IF_NONE_MATCH, "*");
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(data, sizeBytes, -1)
                    .extraHeaders(headers)
                    .build());
        }
        catch (ErrorResponseException e)
        {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("PreconditionFailed".equals(code) || "EntityAlreadyExists".equals(code)
                    || "BucketAlreadyExists".equals(code))
            {
                throw new ObjectAlreadyExistsException("对象已存在: " + bucket + "/" + objectKey);
            }
            throw new ObjectStorageException("MinIO 写入失败: " + code, e);
        }
        catch (Exception e)
        {
            throw new ObjectStorageException("MinIO 写入失败", e);
        }
    }

    @Override
    public byte[] readAll(String bucket, String objectKey, long maxBytes) throws ObjectStorageException
    {
        try (GetObjectResponse in = client.getObject(
                GetObjectArgs.builder().bucket(bucket).object(objectKey).build()))
        {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(chunk)) != -1)
            {
                total += n;
                if (total > maxBytes)
                {
                    throw new ObjectTooLargeException(maxBytes);
                }
                buffer.write(chunk, 0, n);
            }
            return buffer.toByteArray();
        }
        catch (ObjectTooLargeException e)
        {
            throw e;
        }
        catch (ErrorResponseException e)
        {
            throw notFoundOrWrap(e, bucket, objectKey);
        }
        catch (Exception e)
        {
            throw new ObjectStorageException("MinIO 读取失败", e);
        }
    }

    @Override
    public ObjectInfo stat(String bucket, String objectKey) throws ObjectStorageException
    {
        try
        {
            StatObjectResponse stat = client.statObject(
                    StatObjectArgs.builder().bucket(bucket).object(objectKey).build());
            return new ObjectInfo(stat.size());
        }
        catch (ErrorResponseException e)
        {
            throw notFoundOrWrap(e, bucket, objectKey);
        }
        catch (Exception e)
        {
            throw new ObjectStorageException("MinIO 读取失败", e);
        }
    }

    @Override
    public byte[] readRange(String bucket, String objectKey, long start, long end) throws ObjectStorageException
    {
        if (start < 0 || end < start)
        {
            throw new ObjectStorageException("非法区间");
        }
        long length = end - start + 1;
        try (GetObjectResponse in = client.getObject(GetObjectArgs.builder()
                .bucket(bucket)
                .object(objectKey)
                .offset(start)
                .length(length)
                .build()))
        {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) != -1)
            {
                buffer.write(chunk, 0, n);
            }
            return buffer.toByteArray();
        }
        catch (ErrorResponseException e)
        {
            throw notFoundOrWrap(e, bucket, objectKey);
        }
        catch (Exception e)
        {
            throw new ObjectStorageException("MinIO 读取失败", e);
        }
    }

    private ObjectStorageException notFoundOrWrap(ErrorResponseException e, String bucket, String objectKey)
    {
        String code = e.errorResponse() != null ? e.errorResponse().code() : "";
        if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NoSuchBucket".equals(code))
        {
            return new ObjectNotFoundException("对象不存在: " + bucket + "/" + objectKey);
        }
        return new ObjectStorageException("MinIO 错误: " + code, e);
    }
}
