package com.ruoyi.ai.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import static com.ruoyi.ai.agent.AgentJson.JSON;

/** Read bounded bytes before Jackson allocates the registration tree. */
final class BatchRequestBody {
    static final int MAX_PLAN_BYTES = 4 * 1024 * 1024;
    private static final ObjectReader READER = JSON.reader()
        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BatchRequestBody() {}

    static final class TooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    static ObjectNode read(InputStream input, long declaredBytes, int maxBytes) throws IOException {
        if (declaredBytes > maxBytes) throw new TooLarge();
        ByteArrayOutputStream data = new ByteArrayOutputStream(8192);
        byte[] buffer = new byte[8192];
        int remaining = maxBytes;
        int n;
        while ((n = input.read(buffer, 0, Math.min(buffer.length, remaining + 1))) != -1) {
            if (n > remaining) throw new TooLarge();
            if (n == 0) continue;
            data.write(buffer, 0, n);
            remaining -= n;
        }
        byte[] bytes = data.toByteArray();
        checkDepth(bytes);
        try {
            JsonNode node = READER.readTree(bytes);
            if (node != null && node.isObject()) return (ObjectNode) node;
        } catch (IOException malformed) {
            throw new IllegalArgumentException("BATCH_REQUEST_INVALID: 无效 JSON", malformed);
        }
        throw new IllegalArgumentException("BATCH_REQUEST_INVALID: 请求必须是 JSON 对象");
    }

    // JSON syntax bytes are ASCII and not UTF-8 continuation bytes. Reject UTF-16/32 autodetection
    // and deeply nested documents before Jackson allocates the tree.
    private static void checkDepth(byte[] bytes) {
        int depth = 0;
        boolean quoted = false, escape = false;
        for (byte b : bytes) {
            if (b == 0) throw new IllegalArgumentException("BATCH_REQUEST_INVALID: 必须使用 UTF-8");
            if (quoted) {
                if (escape) escape = false;
                else if (b == 92) escape = true;
                else if (b == '"') quoted = false;
            } else if (b == '"') quoted = true;
            else if (b == '{' || b == '[') {
                if (++depth > 32) throw new IllegalArgumentException("BATCH_REQUEST_INVALID: JSON 嵌套过深");
            } else if (b == '}' || b == ']') {
                if (--depth < 0) throw new IllegalArgumentException("BATCH_REQUEST_INVALID: 无效 JSON");
            }
        }
    }
}
