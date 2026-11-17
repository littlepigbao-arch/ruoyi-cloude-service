package com.ruoyi.cmp.util;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * ISO-8601 UTC 时间格式化（视图用，如 2026-11-17T06:00:00Z）
 *
 * @author ruoyi
 */
public final class IsoTime
{
    private static final String PATTERN = "yyyy-MM-dd'T'HH:mm:ss'Z'";

    private IsoTime()
    {
    }

    public static String format(Date date)
    {
        if (date == null)
        {
            return null;
        }
        SimpleDateFormat fmt = new SimpleDateFormat(PATTERN, Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }

    public static Date parse(String text) throws ParseException
    {
        SimpleDateFormat fmt = new SimpleDateFormat(PATTERN, Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.parse(text);
    }
}
