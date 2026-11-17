package com.ruoyi.cmp.util;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.UUID;

/**
 * CMP ID 与源键生成（契约 §3）
 *
 * @author ruoyi
 */
public final class CmpIds
{
    private static final SecureRandom RANDOM = new SecureRandom();

    private CmpIds()
    {
    }

    /**
     * 文档ID：cmp-mvp-<32hex>（40 字符，符合 ^[A-Za-z0-9][A-Za-z0-9._-]*$ 且 ≤64）
     */
    public static String newDocumentId()
    {
        return "cmp-mvp-" + hex32();
    }

    /**
     * CMP 任务ID：cmpj-<32hex>（37 字符，满足列宽 VARCHAR(40)）
     */
    public static String newCmpJobId()
    {
        return "cmpj-" + hex32();
    }

    /**
     * 源对象键：恒为 documentId/source.pdf（必须以 .pdf 结尾、无 .. 空段）
     */
    public static String sourceKey(String documentId)
    {
        return documentId + "/source.pdf";
    }

    private static String hex32()
    {
        // UUIDv4 去横线 = 32 hex；取随机字节自行编码以避免 '-' 替换开销
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        // 置版本/变体位（v4 语义，保持十六进制外观随机）
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x40);
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes)
        {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * 便捷：基于 UUID 的 hex（用于测试对照）
     */
    static String uuidHex()
    {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * SHA-256 hex
     */
    public static String sha256Hex(byte[] data)
    {
        try
        {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash)
            {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        }
        catch (Exception e)
        {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
