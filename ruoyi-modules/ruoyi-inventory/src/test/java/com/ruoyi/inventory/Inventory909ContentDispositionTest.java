package com.ruoyi.inventory;

import com.ruoyi.inventory.controller.Inventory909ContentDisposition;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 8848 下载头解析：filename*（RFC 5987，UTF-8 百分号编码）优先，其次 ASCII filename；
 * 回给浏览器时重建为 filename + filename* 双形式，且清洗 CR/LF。
 */
class Inventory909ContentDispositionTest
{
    private static final String FALLBACK = "inventory909-j_1111.zip";

    @Test
    void parsesFilenameStarAndRebuildsHeader()
    {
        String upstream = "attachment; filename=\"inventory.zip\"; "
                + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip";
        assertEquals("清册成果.zip", Inventory909ContentDisposition.filename(upstream));
        assertEquals("attachment; filename=\"inventory.zip\"; "
                        + "filename*=UTF-8''%E6%B8%85%E5%86%8C%E6%88%90%E6%9E%9C.zip",
                Inventory909ContentDisposition.toHeader(upstream, FALLBACK));
    }

    @Test
    void percentEncodingIsNotFormEncoding()
    {
        // '+' 在 RFC 5987 中是字面量，不能解成空格
        String upstream = "attachment; filename*=utf-8''%E6%B8%85+%E5%86%8C.zip";
        assertEquals("清+册.zip", Inventory909ContentDisposition.filename(upstream));
    }

    @Test
    void filenamesFallBackWhenOnlyFilename()
    {
        String upstream = "attachment; filename=\"report.zip\"";
        assertEquals("report.zip", Inventory909ContentDisposition.filename(upstream));
        assertEquals("attachment; filename=\"report.zip\"; filename*=UTF-8''report.zip",
                Inventory909ContentDisposition.toHeader(upstream, FALLBACK));
    }

    @Test
    void missingOrEmptyHeaderUsesFallback()
    {
        assertNull(Inventory909ContentDisposition.filename(null));
        assertNull(Inventory909ContentDisposition.filename(""));
        assertEquals("attachment; filename=\"" + FALLBACK + "\"; filename*=UTF-8''" + FALLBACK,
                Inventory909ContentDisposition.toHeader(null, FALLBACK));
    }

    @Test
    void quotedSemicolonIsKept()
    {
        String upstream = "attachment; filename=\"a;b.zip\"";
        assertEquals("a;b.zip", Inventory909ContentDisposition.filename(upstream));
        assertTrue(Inventory909ContentDisposition.toHeader(upstream, FALLBACK)
                .contains("filename=\"a;b.zip\""));
    }

    @Test
    void crlfInUpstreamHeaderIsSanitized()
    {
        String upstream = "attachment; filename=\"a\r\nX-Evil: 1.zip\"";
        String header = Inventory909ContentDisposition.toHeader(upstream, FALLBACK);
        assertFalse(header.contains("\r"));
        assertFalse(header.contains("\n"));
    }

    @Test
    void nonAsciiPlainFilenameUsesAsciiFallback()
    {
        String upstream = "attachment; filename=\"清册.zip\"";
        String header = Inventory909ContentDisposition.toHeader(upstream, FALLBACK);
        assertTrue(header.startsWith("attachment; filename=\"" + FALLBACK + "\""));
        assertTrue(header.contains("filename*=UTF-8''%E6%B8%85%E5%86%8C.zip"));
    }

    @Test
    void invalidPercentSequenceIsKeptLiterally()
    {
        assertEquals("%ZZ.zip", Inventory909ContentDisposition.filename("attachment; filename*=UTF-8''%ZZ.zip"));
    }

    @Test
    void unsupportedCharsetFallsBackToUtf8()
    {
        assertEquals("清册.zip",
                Inventory909ContentDisposition.filename("attachment; filename*=X-UNKNOWN''%E6%B8%85%E5%86%8C.zip"));
    }
}
