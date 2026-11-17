package com.ruoyi.cmp;

import com.ruoyi.cmp.util.RangeSpec;
import junit.framework.TestCase;

/**
 * HTTP Range 头解析（bytes=a-b）
 */
public class RangeSpecTest extends TestCase
{
    private static final long SIZE = 1000;

    public void testAbsent()
    {
        assertEquals(RangeSpec.ABSENT, RangeSpec.parse(null, SIZE).getStatus());
        assertEquals(RangeSpec.ABSENT, RangeSpec.parse("", SIZE).getStatus());
    }

    public void testClosedInterval()
    {
        RangeSpec spec = RangeSpec.parse("bytes=0-99", SIZE);
        assertEquals(RangeSpec.OK, spec.getStatus());
        assertEquals(0, spec.getStart());
        assertEquals(99, spec.getEnd());
    }

    public void testOpenEnded()
    {
        RangeSpec spec = RangeSpec.parse("bytes=100-", SIZE);
        assertEquals(RangeSpec.OK, spec.getStatus());
        assertEquals(100, spec.getStart());
        assertEquals(999, spec.getEnd());
    }

    public void testEndClampedToSize()
    {
        RangeSpec spec = RangeSpec.parse("bytes=900-5000", SIZE);
        assertEquals(RangeSpec.OK, spec.getStatus());
        assertEquals(999, spec.getEnd());
    }

    public void testInvalidForms()
    {
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=1000-2000", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=-10", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=abc", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=50-40", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=0-1,4-5", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("items=0-1", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes=", SIZE).getStatus());
        assertEquals(RangeSpec.INVALID, RangeSpec.parse("bytes", SIZE).getStatus());
    }
}
