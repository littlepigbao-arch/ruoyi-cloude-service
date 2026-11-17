package com.ruoyi.cmp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.cmp.util.CanonicalJson;
import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

/**
 * 规范 JSON：键排序、无空白、UTF-8 不转义；语义相同逐字一致
 */
public class CanonicalJsonTest extends TestCase
{
    public void testKeySortingAndCompactness()
    {
        ObjectNode node = CanonicalJson.obj();
        node.put("b", 1);
        node.put("a", 2);
        ObjectNode nested = node.putObject("z");
        nested.put("y", 3);
        nested.put("x", 4);
        assertEquals("{\"a\":2,\"b\":1,\"z\":{\"x\":4,\"y\":3}}", CanonicalJson.canonical(node));
    }

    public void testUnicodeUnescapedAndShaStable()
    {
        ObjectNode node = CanonicalJson.obj();
        node.put("text", "子章节 文本 & <特殊>");
        String canonical = CanonicalJson.canonical(node);
        assertTrue("Unicode 不转义", canonical.contains("子章节"));
        assertEquals("紧凑无分隔空白（值内空白除外）", "{\"text\":\"子章节 文本 & <特殊>\"}", canonical);
        String sha1 = CanonicalJson.canonicalJsonSha256(node);
        String sha2 = CanonicalJson.canonicalJsonSha256(node);
        assertEquals("同对象哈希稳定", sha1, sha2);
        assertEquals("sha 为规范字节 SHA-256",
                com.ruoyi.cmp.util.CmpIds.sha256Hex(canonical.getBytes(StandardCharsets.UTF_8)), sha1);
    }

    public void testOrderIrrelevant()
    {
        ObjectNode a = CanonicalJson.obj();
        a.put("x", 1);
        a.put("y", 2);
        ObjectNode b = CanonicalJson.obj();
        b.put("y", 2);
        b.put("x", 1);
        assertEquals(CanonicalJson.canonical(a), CanonicalJson.canonical(b));
        assertEquals(CanonicalJson.canonicalJsonSha256(a), CanonicalJson.canonicalJsonSha256(b));
    }
}
