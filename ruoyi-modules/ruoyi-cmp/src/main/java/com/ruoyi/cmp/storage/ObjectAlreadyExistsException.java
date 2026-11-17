package com.ruoyi.cmp.storage;

/**
 * 独占创建冲突：对象已存在（禁止覆盖）
 *
 * @author ruoyi
 */
public class ObjectAlreadyExistsException extends ObjectStorageException
{
    public ObjectAlreadyExistsException(String message)
    {
        super(message);
    }
}
