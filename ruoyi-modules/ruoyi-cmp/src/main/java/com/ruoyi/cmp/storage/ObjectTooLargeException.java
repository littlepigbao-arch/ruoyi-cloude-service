package com.ruoyi.cmp.storage;

/**
 * 读取超出单对象字节上限（有界读取保护）
 *
 * @author ruoyi
 */
public class ObjectTooLargeException extends ObjectStorageException
{
    private final long limitBytes;

    public ObjectTooLargeException(long limitBytes)
    {
        super("对象超过读取上限 " + limitBytes + " 字节");
        this.limitBytes = limitBytes;
    }

    public long getLimitBytes()
    {
        return limitBytes;
    }
}
