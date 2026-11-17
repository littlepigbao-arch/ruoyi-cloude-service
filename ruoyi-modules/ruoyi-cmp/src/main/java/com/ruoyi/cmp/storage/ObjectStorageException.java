package com.ruoyi.cmp.storage;

/**
 * 对象存储异常基类
 *
 * @author ruoyi
 */
public class ObjectStorageException extends Exception
{
    public ObjectStorageException(String message)
    {
        super(message);
    }

    public ObjectStorageException(String message, Throwable cause)
    {
        super(message, cause);
    }
}
