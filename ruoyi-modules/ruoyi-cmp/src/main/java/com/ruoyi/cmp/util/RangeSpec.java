package com.ruoyi.cmp.util;

/**
 * HTTP Range 解析结果（bytes=a-b）
 *
 * @author ruoyi
 */
public final class RangeSpec
{
    /** 解析失败（416） */
    public static final int INVALID = -1;

    /** 未携带 Range 头 */
    public static final int ABSENT = 0;

    /** 合法区间 */
    public static final int OK = 1;

    private final int status;
    private final long start;
    private final long end;

    private RangeSpec(int status, long start, long end)
    {
        this.status = status;
        this.start = start;
        this.end = end;
    }

    public static RangeSpec absent()
    {
        return new RangeSpec(ABSENT, -1, -1);
    }

    public static RangeSpec invalid()
    {
        return new RangeSpec(INVALID, -1, -1);
    }

    public static RangeSpec of(long start, long end)
    {
        return new RangeSpec(OK, start, end);
    }

    public int getStatus()
    {
        return status;
    }

    public long getStart()
    {
        return start;
    }

    public long getEnd()
    {
        return end;
    }

    /**
     * 解析 "Range: bytes=a-b"（仅支持单区间、suffix 形式 bytes=-N 暂不支持，按非法处理）
     *
     * @param header   Range 头值（可为 null）
     * @param fileSize 对象总字节数
     */
    public static RangeSpec parse(String header, long fileSize)
    {
        if (header == null || header.trim().isEmpty())
        {
            return absent();
        }
        String h = header.trim();
        if (!h.startsWith("bytes="))
        {
            return invalid();
        }
        String spec = h.substring("bytes=".length()).trim();
        if (spec.contains(",") || spec.isEmpty())
        {
            return invalid();
        }
        int dash = spec.indexOf('-');
        if (dash <= 0)
        {
            // 不支持 suffix（bytes=-500）与空起点的其他形态
            return invalid();
        }
        String startText = spec.substring(0, dash).trim();
        String endText = spec.substring(dash + 1).trim();
        long start;
        try
        {
            start = Long.parseLong(startText);
        }
        catch (NumberFormatException e)
        {
            return invalid();
        }
        if (start < 0 || start >= fileSize)
        {
            return invalid();
        }
        long end;
        if (endText.isEmpty())
        {
            end = fileSize - 1;
        }
        else
        {
            try
            {
                end = Long.parseLong(endText);
            }
            catch (NumberFormatException e)
            {
                return invalid();
            }
            if (end < start)
            {
                return invalid();
            }
            end = Math.min(end, fileSize - 1);
        }
        return of(start, end);
    }
}
