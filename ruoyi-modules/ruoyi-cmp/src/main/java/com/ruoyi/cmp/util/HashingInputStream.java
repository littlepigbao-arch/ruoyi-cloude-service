package com.ruoyi.cmp.util;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;

/**
 * 边读边算 SHA-256 与字节数的输入流（上传实算）
 *
 * @author ruoyi
 */
public class HashingInputStream extends InputStream
{
    private final InputStream in;
    private final MessageDigest digest;
    private long count;

    public HashingInputStream(InputStream in)
    {
        try
        {
            this.in = in;
            this.digest = MessageDigest.getInstance("SHA-256");
        }
        catch (Exception e)
        {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    @Override
    public int read() throws IOException
    {
        int b = in.read();
        if (b >= 0)
        {
            digest.update((byte) b);
            count++;
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException
    {
        int n = in.read(b, off, len);
        if (n > 0)
        {
            digest.update(b, off, n);
            count += n;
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

    public String digestHex()
    {
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(64);
        for (byte h : hash)
        {
            sb.append(Character.forDigit((h >> 4) & 0xF, 16));
            sb.append(Character.forDigit(h & 0xF, 16));
        }
        return sb.toString();
    }
}
