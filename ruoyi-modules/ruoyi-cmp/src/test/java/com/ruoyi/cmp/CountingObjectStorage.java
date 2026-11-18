package com.ruoyi.cmp;

import com.ruoyi.cmp.fakes.FakeObjectStorage;

/**
 * 计数版对象存储（TASK-CMP-STATUS-QUERY-03 SQ04）：
 * 任何读取/元信息访问都累加，用来证明"轻量状态查询一次都没碰 MinIO"。
 *
 * @author ruoyi
 */
public class CountingObjectStorage extends FakeObjectStorage
{
    private int calls;

    public int getCalls()
    {
        return calls;
    }

    public void reset()
    {
        calls = 0;
    }

    @Override
    public byte[] readAll(String bucket, String objectKey, long maxBytes) throws com.ruoyi.cmp.storage.ObjectStorageException
    {
        calls++;
        return super.readAll(bucket, objectKey, maxBytes);
    }

    @Override
    public com.ruoyi.cmp.storage.ObjectInfo stat(String bucket, String objectKey) throws com.ruoyi.cmp.storage.ObjectStorageException
    {
        calls++;
        return super.stat(bucket, objectKey);
    }

    @Override
    public byte[] readRange(String bucket, String objectKey, long start, long end) throws com.ruoyi.cmp.storage.ObjectStorageException
    {
        calls++;
        return super.readRange(bucket, objectKey, start, end);
    }
}
