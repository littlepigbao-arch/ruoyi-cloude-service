package com.ruoyi.cmp.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * 本地目录对象存储（开发用）：root/bucket/objectKey
 *
 * 独占创建用 CREATE_NEW 保证原子不覆盖。
 *
 * @author ruoyi
 */
public class LocalDirObjectStorage implements ObjectStorage
{
    private final Path root;

    public LocalDirObjectStorage(String rootDir)
    {
        if (rootDir == null || rootDir.trim().isEmpty())
        {
            throw new IllegalArgumentException("本地存储根目录不能为空");
        }
        this.root = Paths.get(rootDir).toAbsolutePath().normalize();
    }

    public Path getRoot()
    {
        return root;
    }

    private Path resolve(String bucket, String objectKey) throws ObjectStorageException
    {
        if (bucket == null || bucket.trim().isEmpty())
        {
            throw new ObjectStorageException("bucket 不能为空");
        }
        if (objectKey == null || objectKey.trim().isEmpty() || objectKey.contains(".."))
        {
            throw new ObjectStorageException("非法 objectKey");
        }
        Path base = root.resolve(bucket).normalize();
        Path target = base.resolve(objectKey).normalize();
        if (!target.startsWith(base))
        {
            throw new ObjectStorageException("objectKey 越出 bucket 目录");
        }
        return target;
    }

    @Override
    public void putExclusive(String bucket, String objectKey, InputStream data, long sizeBytes)
            throws ObjectStorageException
    {
        Path target = resolve(bucket, objectKey);
        try
        {
            Files.createDirectories(target.getParent());
            // 先写临时文件再原子移动，避免半截文件冒充成品；CREATE_NEW 保证不覆盖
            Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
            try
            {
                Files.copy(data, tmp, StandardCopyOption.REPLACE_EXISTING);
                try
                {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                }
                catch (java.nio.file.AtomicMoveNotSupportedException e)
                {
                    Files.move(tmp, target);
                }
            }
            finally
            {
                Files.deleteIfExists(tmp);
            }
        }
        catch (FileAlreadyExistsException e)
        {
            throw new ObjectAlreadyExistsException("对象已存在: " + bucket + "/" + objectKey);
        }
        catch (IOException e)
        {
            throw new ObjectStorageException("本地写入失败", e);
        }
    }

    @Override
    public byte[] readAll(String bucket, String objectKey, long maxBytes) throws ObjectStorageException
    {
        Path target = resolve(bucket, objectKey);
        if (!Files.isRegularFile(target))
        {
            throw new ObjectNotFoundException("对象不存在: " + bucket + "/" + objectKey);
        }
        try
        {
            long size = Files.size(target);
            if (size > maxBytes)
            {
                throw new ObjectTooLargeException(maxBytes);
            }
            return Files.readAllBytes(target);
        }
        catch (ObjectTooLargeException e)
        {
            throw e;
        }
        catch (IOException e)
        {
            throw new ObjectStorageException("本地读取失败", e);
        }
    }

    @Override
    public ObjectInfo stat(String bucket, String objectKey) throws ObjectStorageException
    {
        Path target = resolve(bucket, objectKey);
        if (!Files.isRegularFile(target))
        {
            throw new ObjectNotFoundException("对象不存在: " + bucket + "/" + objectKey);
        }
        try
        {
            return new ObjectInfo(Files.size(target));
        }
        catch (IOException e)
        {
            throw new ObjectStorageException("本地读取失败", e);
        }
    }

    @Override
    public byte[] readRange(String bucket, String objectKey, long start, long end) throws ObjectStorageException
    {
        Path target = resolve(bucket, objectKey);
        if (!Files.isRegularFile(target))
        {
            throw new ObjectNotFoundException("对象不存在: " + bucket + "/" + objectKey);
        }
        if (start < 0 || end < start)
        {
            throw new ObjectStorageException("非法区间");
        }
        try (RandomAccessFile raf = new RandomAccessFile(target.toFile(), "r"))
        {
            long length = raf.length();
            long effectiveEnd = Math.min(end, length - 1);
            int len = (int) (effectiveEnd - start + 1);
            byte[] out = new byte[len];
            raf.seek(start);
            int read = 0;
            while (read < len)
            {
                int n = raf.read(out, read, len - read);
                if (n < 0)
                {
                    break;
                }
                read += n;
            }
            if (read < len)
            {
                byte[] trimmed = new byte[read];
                System.arraycopy(out, 0, trimmed, 0, read);
                return trimmed;
            }
            return out;
        }
        catch (IOException e)
        {
            throw new ObjectStorageException("本地读取失败", e);
        }
    }
}
