package com.ruoyi.cmp.storage;

/**
 * 对象元信息
 *
 * @author ruoyi
 */
public class ObjectInfo
{
    private final long sizeBytes;

    public ObjectInfo(long sizeBytes)
    {
        this.sizeBytes = sizeBytes;
    }

    public long getSizeBytes()
    {
        return sizeBytes;
    }
}
