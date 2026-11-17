package com.ruoyi.cmp;

import com.ruoyi.cmp.util.CmpIds;
import junit.framework.TestCase;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * documentId / sourceKey 不变量（契约 §3）
 */
public class CmpUploadKeyTest extends TestCase
{
    private static final Pattern DOCUMENT_ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*$");

    public void testDocumentIdShape()
    {
        String id = CmpIds.newDocumentId();
        assertTrue("须以 cmp-mvp- 前缀", id.startsWith("cmp-mvp-"));
        assertEquals("长度须为 40", 40, id.length());
        assertTrue("须符合 Python DocumentId 契约", DOCUMENT_ID_PATTERN.matcher(id).matches());
        assertTrue("须 ≤64", id.length() <= 64);
    }

    public void testSourceKeyBinding()
    {
        String id = CmpIds.newDocumentId();
        String key = CmpIds.sourceKey(id);
        assertTrue("须以 documentId/ 前缀", key.startsWith(id + "/"));
        assertTrue("须以 .pdf 结尾", key.endsWith(".pdf"));
        assertFalse("不得包含 ..", key.contains(".."));
        assertFalse("不得有空段", key.contains("//"));
        assertEquals("键形态", id + "/source.pdf", key);
    }

    public void testUniquenessAcrossGenerations()
    {
        Set<String> ids = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 1000; i++)
        {
            String id = CmpIds.newDocumentId();
            assertTrue("documentId 重复", ids.add(id));
            assertTrue("sourceKey 重复", keys.add(CmpIds.sourceKey(id)));
        }
    }

    public void testCmpJobIdFitsColumn()
    {
        String cmpJobId = CmpIds.newCmpJobId();
        assertTrue("须以 cmpj- 前缀", cmpJobId.startsWith("cmpj-"));
        assertTrue("须 ≤40（列宽）", cmpJobId.length() <= 40);
        assertEquals(37, cmpJobId.length());
    }
}
