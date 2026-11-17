package com.ruoyi.cmp.fakes;

import com.ruoyi.cmp.storage.ObjectAlreadyExistsException;
import com.ruoyi.cmp.storage.ObjectInfo;
import com.ruoyi.cmp.storage.ObjectNotFoundException;
import com.ruoyi.cmp.storage.ObjectStorage;
import com.ruoyi.cmp.storage.ObjectStorageException;
import com.ruoyi.cmp.storage.ObjectTooLargeException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 内存版对象存储（测试用）
 */
public class FakeObjectStorage implements ObjectStorage
{
    private final Map<String, byte[]> objects = new HashMap<>();

    private static String id(String bucket, String key)
    {
        return bucket + "/" + key;
    }

    public void seed(String bucket, String key, byte[] bytes)
    {
        objects.put(id(bucket, key), bytes);
    }

    public boolean contains(String bucket, String key)
    {
        return objects.containsKey(id(bucket, key));
    }

    @Override
    public void putExclusive(String bucket, String objectKey, InputStream data, long sizeBytes)
            throws ObjectStorageException
    {
        if (objects.containsKey(id(bucket, objectKey)))
        {
            throw new ObjectAlreadyExistsException("已存在");
        }
        try
        {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = data.read(chunk)) != -1)
            {
                buffer.write(chunk, 0, n);
            }
            objects.put(id(bucket, objectKey), buffer.toByteArray());
        }
        catch (IOException e)
        {
            throw new ObjectStorageException("写入失败", e);
        }
    }

    @Override
    public byte[] readAll(String bucket, String objectKey, long maxBytes) throws ObjectStorageException
    {
        byte[] bytes = objects.get(id(bucket, objectKey));
        if (bytes == null)
        {
            throw new ObjectNotFoundException("不存在");
        }
        if (bytes.length > maxBytes)
        {
            throw new ObjectTooLargeException(maxBytes);
        }
        return bytes;
    }

    @Override
    public ObjectInfo stat(String bucket, String objectKey) throws ObjectStorageException
    {
        byte[] bytes = objects.get(id(bucket, objectKey));
        if (bytes == null)
        {
            throw new ObjectNotFoundException("不存在");
        }
        return new ObjectInfo(bytes.length);
    }

    @Override
    public byte[] readRange(String bucket, String objectKey, long start, long end) throws ObjectStorageException
    {
        byte[] bytes = objects.get(id(bucket, objectKey));
        if (bytes == null)
        {
            throw new ObjectNotFoundException("不存在");
        }
        int from = (int) start;
        int to = (int) Math.min(end, bytes.length - 1);
        byte[] out = new byte[to - from + 1];
        System.arraycopy(bytes, from, out, 0, out.length);
        return out;
    }
}
