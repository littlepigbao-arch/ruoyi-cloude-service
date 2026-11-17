package com.ruoyi.cmp.storage;

import java.io.InputStream;

/**
 * 对象存储抽象：源/结构/资产三桶统一读写；真实桶实现可后续注入替换
 *
 * 安全约定：
 * <ul>
 *   <li>putExclusive 永不覆盖已存在对象（独占创建）；</li>
 *   <li>所有读取均为有界读取（调用方给定 maxBytes）；</li>
 *   <li>bucket/key 一律服务端拼装，前端不可指定。</li>
 * </ul>
 *
 * @author ruoyi
 */
public interface ObjectStorage
{
    /**
     * 独占创建对象；已存在时抛 ObjectAlreadyExistsException
     */
    void putExclusive(String bucket, String objectKey, InputStream data, long sizeBytes)
            throws ObjectStorageException;

    /**
     * 有界读取整个对象
     *
     * @throws ObjectTooLargeException 超过 maxBytes
     */
    byte[] readAll(String bucket, String objectKey, long maxBytes) throws ObjectStorageException;

    /**
     * 对象元信息（不存在抛 ObjectNotFoundException）
     */
    ObjectInfo stat(String bucket, String objectKey) throws ObjectStorageException;

    /**
     * 读取 [start, end] 闭区间字节（HTTP Range 语义）
     */
    byte[] readRange(String bucket, String objectKey, long start, long end) throws ObjectStorageException;
}
