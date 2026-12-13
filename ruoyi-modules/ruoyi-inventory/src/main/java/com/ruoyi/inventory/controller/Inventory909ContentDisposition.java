package com.ruoyi.inventory.controller;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 8848 下载响应的 Content-Disposition 解析与浏览器头重建（RFC 6266 / RFC 5987）。
 *
 * 上游格式（契约 §2.4）：
 *   attachment; filename="<ASCII 兜底>"; filename*=UTF-8''<percent-encoded>
 * Java 回给浏览器时统一重建为同样形状，并把 filename* 解出的真实文件名作为
 * 主要文件名（ASCII 兜底仅在无 filename* 时回退）。不转发上游原始头，避免 CRLF 注入。
 *
 * @author ruoyi
 */
public final class Inventory909ContentDisposition
{
    private static final String DEFAULT_FALLBACK = "inventory909.zip";

    private Inventory909ContentDisposition()
    {
    }

    /**
     * 构建回给浏览器的 Content-Disposition。
     *
     * @param upstreamDisposition 8848 返回的头（可空）
     * @param fallbackName 无可用文件名时的兜底（应仅含 ASCII，如 inventory909-j_xxx.zip）
     */
    public static String toHeader(String upstreamDisposition, String fallbackName)
    {
        String fallback = isAsciiPrintable(fallbackName) ? fallbackName : DEFAULT_FALLBACK;
        String filename = filename(upstreamDisposition);
        String upstreamAscii = plainFilename(upstreamDisposition);
        if (filename == null || filename.trim().isEmpty())
        {
            filename = fallback;
        }
        // ASCII 兜底优先沿用 8848 自带的 filename，其次用调用方给的兜底名。
        String ascii = isAsciiPrintable(upstreamAscii) ? upstreamAscii
                : (isAsciiPrintable(filename) ? filename : fallback);
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + rfc5987Encode(filename);
    }

    /**
     * 解析文件名：filename* 优先（RFC 5987），否则 filename；都没有返回 null。
     * 解码结果做 CR/LF 清洗。
     */
    public static String filename(String header)
    {
        String extended = extendedFilename(header);
        if (extended != null && !extended.isEmpty())
        {
            return extended;
        }
        return plainFilename(header);
    }

    /** 仅取 ASCII 形态的 filename 参数（filename* 不参与），用于浏览器兜底文件名。 */
    public static String plainFilename(String header)
    {
        if (header == null || header.trim().isEmpty())
        {
            return null;
        }
        for (String part : splitTopLevel(header))
        {
            int eq = part.indexOf('=');
            if (eq <= 0)
            {
                continue;
            }
            String name = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if ("filename".equals(name))
            {
                return sanitize(unquote(part.substring(eq + 1).trim()));
            }
        }
        return null;
    }

    private static String extendedFilename(String header)
    {
        if (header == null || header.trim().isEmpty())
        {
            return null;
        }
        for (String part : splitTopLevel(header))
        {
            int eq = part.indexOf('=');
            if (eq <= 0)
            {
                continue;
            }
            String name = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if ("filename*".equals(name))
            {
                return decodeExtended(part.substring(eq + 1).trim());
            }
        }
        return null;
    }

    private static String decodeExtended(String value)
    {
        String text = value.trim();
        String charsetName = null;
        String encoded = text;
        int first = text.indexOf('\'');
        if (first > 0)
        {
            int second = text.indexOf('\'', first + 1);
            if (second > first)
            {
                charsetName = text.substring(0, first);
                encoded = text.substring(second + 1);
            }
        }
        Charset charset = StandardCharsets.UTF_8;
        if (charsetName != null && !charsetName.isEmpty())
        {
            try
            {
                charset = Charset.forName(charsetName);
            }
            catch (Exception ignored)
            {
                charset = StandardCharsets.UTF_8;
            }
        }
        return sanitize(percentDecode(encoded, charset));
    }

    /** RFC 5987 值：%XX 按字节解码；'+' 保持字面量（不是 form 编码）。 */
    private static String percentDecode(String value, Charset charset)
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length())
            {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0)
                {
                    out.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] bytes = String.valueOf(c).getBytes(charset);
            out.write(bytes, 0, bytes.length);
        }
        return new String(out.toByteArray(), charset);
    }

    private static String rfc5987Encode(String value)
    {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length * 3);
        for (byte b : bytes)
        {
            int c = b & 0xFF;
            if (isAttrChar(c))
            {
                encoded.append((char) c);
            }
            else
            {
                encoded.append('%');
                String hex = Integer.toHexString(c).toUpperCase(Locale.ROOT);
                if (hex.length() == 1)
                {
                    encoded.append('0');
                }
                encoded.append(hex);
            }
        }
        return encoded.toString();
    }

    /** RFC 5987 attr-char。 */
    private static boolean isAttrChar(int c)
    {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || "!#$&+-.^_`|~".indexOf(c) >= 0;
    }

    /** 按分号切分，忽略引号内的分号（filename="a;b.zip"）。 */
    private static List<String> splitTopLevel(String header)
    {
        List<String> parts = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < header.length(); i++)
        {
            char c = header.charAt(i);
            if (c == '\\' && quoted && i + 1 < header.length())
            {
                current.append(c).append(header.charAt(++i));
            }
            else if (c == '"')
            {
                quoted = !quoted;
                current.append(c);
            }
            else if (c == ';' && !quoted)
            {
                parts.add(current.toString());
                current.setLength(0);
            }
            else
            {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    private static String unquote(String value)
    {
        String text = value.trim();
        if (text.length() >= 2 && text.charAt(0) == '"' && text.charAt(text.length() - 1) == '"')
        {
            text = text.substring(1, text.length() - 1);
            StringBuilder unescaped = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++)
            {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < text.length())
                {
                    unescaped.append(text.charAt(++i));
                }
                else
                {
                    unescaped.append(c);
                }
            }
            return unescaped.toString();
        }
        return text;
    }

    /** 去掉 CR/LF（防响应头注入）与首尾空白。 */
    private static String sanitize(String value)
    {
        if (value == null)
        {
            return null;
        }
        return value.replace("\r", "").replace("\n", "").trim();
    }

    /** 不含引号/反斜杠/控制字符的可见 ASCII。 */
    private static boolean isAsciiPrintable(String value)
    {
        if (value == null || value.isEmpty())
        {
            return false;
        }
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E || c == '"' || c == '\\')
            {
                return false;
            }
        }
        return true;
    }
}
