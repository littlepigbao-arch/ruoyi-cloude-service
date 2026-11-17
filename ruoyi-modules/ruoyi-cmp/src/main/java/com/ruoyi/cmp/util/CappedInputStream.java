package com.ruoyi.cmp.util;

import java.io.IOException;
import java.io.InputStream;

/**
 * 大小上限流：读取超过 cap 字节即抛 SizeLimitExceeded（ unchecked ）
 *
 * @author ruoyi
 */
public class CappedInputStream extends InputStream
{
    /** 超上限信号（携带时已读字节数由包装层 HashingInputStream 给出） */
    public static class SizeLimitExceeded extends RuntimeException
    {
    }

    private final InputStream in;
    private final long cap;
    private long count;

    public CappedInputStream(InputStream in, long cap)
    {
        this.in = in;
        this.cap = cap;
    }

    @Override
    public int read() throws IOException
    {
        int b = in.read();
        if (b >= 0)
        {
            count++;
            if (count > cap)
            {
                throw new SizeLimitExceeded();
            }
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException
    {
        int n = in.read(b, off, len);
        if (n > 0)
        {
            count += n;
            if (count > cap)
            {
                throw new SizeLimitExceeded();
            }
        }
        return n;
    }

    @Override
    public void close() throws IOException
    {
        in.close();
    }

    public long getCount()
    {
        return count;
    }
}
