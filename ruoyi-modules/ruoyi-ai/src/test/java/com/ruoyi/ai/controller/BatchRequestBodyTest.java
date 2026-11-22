package com.ruoyi.ai.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import junit.framework.TestCase;

public class BatchRequestBodyTest extends TestCase {
    private static ObjectNode read(String json, long declared, int max) throws IOException {
        return BatchRequestBody.read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), declared, max);
    }

    public void testActualUtf8BoundaryWithoutLengthAndWithShortLength() throws Exception {
        String body = "{\"v\":\"表\"}";
        int n = body.getBytes(StandardCharsets.UTF_8).length;
        assertEquals("表", read(body, -1, n).path("v").asText());
        for (long head : new long[]{-1, 1, n}) {
            try {
                read(body, head, n - 1);
                fail("oversize accepted");
            } catch (BatchRequestBody.TooLarge expected) {
                // Includes both requests without Content-Length and misleading lengths.
            }
        }
    }

    public void testOversizeWinsBeforeParsing() throws Exception {
        try {
            read("not JSON", -1, 4);
            fail("oversize body must not be parsed");
        } catch (BatchRequestBody.TooLarge expected) {
            // The body reader did not ask Jackson to parse the malformed bytes.
        }
    }

    public void testRejectsAmbiguousOrDeepInput() throws Exception {
        StringBuilder nested = new StringBuilder("{\"v\":");
        for (int i = 0; i < 40; i++) nested.append('[');
        assertEquals("[{}", read("{\"v\":\"[{}\"}", -1, 256).path("v").asText());
        for (String body : new String[]{"{}{}", "[]", "{\"v\":1,\"v\":2}", nested.toString()}) {
            try {
                read(body, -1, 256);
                fail("ambiguous or deep input accepted");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().startsWith("BATCH_REQUEST_INVALID"));
            }
        }
    }
}
