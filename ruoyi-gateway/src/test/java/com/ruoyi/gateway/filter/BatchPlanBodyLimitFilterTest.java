package com.ruoyi.gateway.filter;

import io.netty.buffer.PooledByteBufAllocator;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import junit.framework.TestCase;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.core.io.buffer.NettyDataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import com.ruoyi.gateway.config.properties.XssProperties;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class BatchPlanBodyLimitFilterTest extends TestCase
{
    private static final String PATH = "/ai/agent/batch-plans";
    private static final int LIMIT = 4 * 1024 * 1024;
    private static final DefaultDataBufferFactory BUFFERS = new DefaultDataBufferFactory();
    private final BatchPlanBodyLimitFilter filter = new BatchPlanBodyLimitFilter();

    public void testExactChunkedLimitReplaysBodyIntoExistingFilterChain()
    {
        byte[] first = new byte[LIMIT - 1];
        first[0] = 37;
        MockServerWebExchange exchange = exchange(HttpMethod.POST, PATH, null,
            BUFFERS.wrap(first), BUFFERS.wrap(new byte[] {53}));
        filter.filter(exchange, forwarded -> DataBufferUtils.join(forwarded.getRequest().getBody())
            .doOnNext(body -> {
                assertEquals(LIMIT, body.readableByteCount());
                assertEquals(37, body.getByte(0));
                assertEquals(53, body.getByte(LIMIT - 1));
                DataBufferUtils.release(body);
            }).then()).block();
        assertNull(exchange.getResponse().getStatusCode());
        assertTrue(filter.getOrder() < new XssFilter().getOrder());
    }

    /**
     * D1 acceptance: the 413 must survive the client connection. Once the wire limit is exceeded
     * the oversize tail is drained chunk by chunk (dropped and released immediately, never
     * aggregated or copied), so an uploading browser/proxy cannot be reset away from the
     * response; the tail is consumed, pooled buffers are freed, downstream never runs.
     */
    public void testOverflowWithinDrainCapIsDrainedThenRejectedWithoutDownstream()
    {
        NettyDataBufferFactory pooled = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        NettyDataBuffer first = pooled.allocateBuffer(LIMIT);
        first.writePosition(LIMIT);
        NettyDataBuffer over = pooled.allocateBuffer(1);
        over.writePosition(1);
        AtomicBoolean tailSubscribed = new AtomicBoolean();
        Flux<DataBuffer> body = Flux.<DataBuffer>just(first, over)
            .concatWith(Flux.defer(() -> {
                tailSubscribed.set(true);
                return Flux.empty();
            }));
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked").body(body);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        try
        {
            filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
                .block();
            assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
            assertTrue("overflow tail must be drained, not cancelled", tailSubscribed.get());
            assertTrue("413 must carry the explicit oversize message", responseBody(exchange).contains("请求体超过"));
            assertEquals(0, first.getNativeBuffer().refCnt());
            assertEquals(0, over.getNativeBuffer().refCnt());
        }
        finally
        {
            DataBufferUtils.release(first);
            DataBufferUtils.release(over);
        }
    }

    /**
     * P1 review: the drain budget counts only the oversize portion dropped after the wire limit
     * was exceeded, and exhausting it must abort consumption instead of reading the whole body.
     * A LIMIT head plus 20 MiB tail in 1 MiB chunks with a 4 MiB injected byte budget has to
     * stop consuming right around LIMIT + budget bytes, still answer 413, and never forward.
     */
    public void testDrainByteCapAppliesToOversizePortionAndStopsConsumption()
    {
        int chunkBytes = 1024 * 1024;
        int totalChunks = 24; // LIMIT (4 MiB) + 20 MiB tail, one MiB per chunk
        AtomicLong deliveredBytes = new AtomicLong();
        Flux<DataBuffer> body = Flux.range(0, totalChunks)
            .map(index -> (DataBuffer) BUFFERS.wrap(new byte[chunkBytes]))
            .doOnNext(buffer -> deliveredBytes.addAndGet(buffer.readableByteCount()));
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked").body(body);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.drainByteCapBytes = LIMIT;
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block();
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
        assertTrue("consumption must stop near LIMIT + drain byte cap, was " + deliveredBytes.get()
                + " bytes (budget " + filter.drainByteCapBytes + ")",
            deliveredBytes.get() <= LIMIT + filter.drainByteCapBytes + chunkBytes);
        assertTrue("the wire-limit head must be consumed to detect the oversize",
            deliveredBytes.get() >= LIMIT);
        assertTrue("the whole body must not be consumed, was " + deliveredBytes.get() + " bytes",
            deliveredBytes.get() < (long) totalChunks * chunkBytes);
        assertTrue("413 must carry the explicit oversize message", responseBody(exchange).contains("请求体超过"));
    }

    /**
     * P1 review: the drain phase is bounded in time as well. Oversize chunks trickling in
     * slower than the drain time budget (120 ms spacing vs. a 50 ms injected budget) must stop
     * being consumed near the budget instead of being read to the end; the 413 is still sent,
     * though on this aborted path the transport may already have broken mid-upload.
     */
    public void testDrainTimeCapStopsSlowOversizeConsumption()
    {
        int chunkBytes = 1024 * 1024;
        int headChunks = 4;  // exactly the wire limit
        int tailChunks = 8;  // 8 MiB oversize tail; 12 MiB in total, within the byte budget
        AtomicLong deliveredChunks = new AtomicLong();
        Flux<DataBuffer> body = Flux.range(0, headChunks + tailChunks)
            .map(index -> (DataBuffer) BUFFERS.wrap(new byte[chunkBytes]))
            .delayElements(Duration.ofMillis(120))
            .doOnNext(buffer -> deliveredChunks.incrementAndGet());
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked").body(body);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.drainTimeCapNanos = 50_000_000L; // 50 ms, far below the 120 ms chunk spacing
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block();
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
        assertTrue("consumption must stop near the drain time cap, was " + deliveredChunks.get()
                + " of " + (headChunks + tailChunks) + " chunks",
            deliveredChunks.get() <= headChunks + 2);
        assertTrue("the whole body must not be consumed, was " + deliveredChunks.get() + " chunks",
            deliveredChunks.get() < headChunks + tailChunks);
        assertTrue("413 must carry the explicit oversize message", responseBody(exchange).contains("请求体超过"));
    }

    /**
     * P1 review: the drain time cap must terminate draining even when the client stops
     * sending the body while keeping the connection open (no further chunks, no close).
     * The old per-chunk nanoTime check only ran when the next chunk arrived, so this body —
     * one oversize chunk, then silence — stalled forever. With a 50 ms injected budget the
     * 413 must arrive in bounded time; the whole call is bounded so a regression hangs as a
     * timeout failure instead of stalling the build.
     */
    public void testDrainDeadlineFiresWithoutFurtherChunks()
    {
        NettyDataBufferFactory pooled = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        NettyDataBuffer first = pooled.allocateBuffer(LIMIT + 1);
        first.writePosition(LIMIT + 1);
        Flux<DataBuffer> body = Flux.<DataBuffer>just(first).concatWith(Flux.<DataBuffer>never());
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked").body(body);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.drainTimeCapNanos = 50_000_000L; // 50 ms, while the body stays silent
        try
        {
            filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
                .block(Duration.ofMillis(1500));
            assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
            assertTrue("413 must carry the explicit oversize message", responseBody(exchange).contains("请求体超过"));
            assertEquals("the dropped oversize chunk must be released", 0, first.getNativeBuffer().refCnt());
        }
        finally
        {
            DataBufferUtils.release(first);
        }
    }

    /**
     * P1 review, declared-oversize variant (the reviewer's repro): a declared Content-Length
     * above the wire limit enters drain mode before the first chunk; if the client then never
     * sends the body at all while keeping the connection open, the armed deadline (50 ms) must
     * still end the wait with the 413 instead of stalling until the socket dies.
     */
    public void testDeclaredOversizeStallDeadlineFires()
    {
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .contentLength(LIMIT + 1L).body(Flux.<DataBuffer>never());
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.drainTimeCapNanos = 50_000_000L; // 50 ms, while the body stays silent
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block(Duration.ofMillis(1500));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
        assertTrue("413 must carry the explicit oversize message", responseBody(exchange).contains("请求体超过"));
    }

    /**
     * P1 review: an upstream read error must release the already-aggregated pooled head before
     * the error propagates (previously the buffer stayed retained at refCnt 1, because the
     * error path skipped finish() and had no cleanup). The error itself must not be swallowed
     * or retyped, and downstream must not run.
     */
    public void testUpstreamReadErrorReleasesAggregatedBuffers()
    {
        NettyDataBufferFactory pooled = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        NettyDataBuffer first = pooled.allocateBuffer(1);
        first.write((byte) 123);
        RuntimeException upstreamFailure = new RuntimeException("upstream boom");
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked")
            .body(Flux.concat(Flux.<DataBuffer>just(first), Flux.<DataBuffer>error(upstreamFailure)));
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        try
        {
            try
            {
                filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
                    .block(Duration.ofSeconds(5));
                fail("the upstream read error must propagate, not be swallowed");
            }
            catch (RuntimeException error)
            {
                assertSame("the error must keep its type and identity", upstreamFailure, error);
            }
            assertEquals("the aggregated pooled buffer must be released on read error",
                0, first.getNativeBuffer().refCnt());
        }
        finally
        {
            DataBufferUtils.release(first);
        }
    }

    /**
     * P1 review: cancelling the request (client disconnecting) must release the aggregated
     * pooled head immediately via doOnCancel. Regression guard that the release survives
     * every path which cancels the body subscription, including the drain deadline's
     * takeUntilOther cancellation wiring.
     */
    public void testCancellationReleasesAggregatedBuffers()
    {
        NettyDataBufferFactory pooled = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        NettyDataBuffer first = pooled.allocateBuffer(1);
        first.write((byte) 123);
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .header("Transfer-Encoding", "chunked")
            .body(Flux.concat(Flux.<DataBuffer>just(first), Flux.<DataBuffer>never()));
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        try
        {
            Disposable subscription = filter.filter(exchange,
                forwarded -> Mono.error(new AssertionError("must not forward"))).subscribe();
            subscription.dispose();
            assertEquals("the aggregated pooled buffer must be released on cancellation",
                0, first.getNativeBuffer().refCnt());
        }
        finally
        {
            DataBufferUtils.release(first);
        }
    }

    /** Declared oversize within the drain cap is consumed before answering (the +1 byte case). */
    public void testDeclaredOversizeWithinDrainCapIsConsumedThenRejected()
    {
        AtomicBoolean subscribed = new AtomicBoolean();
        Flux<DataBuffer> body = Flux.defer(() -> {
            subscribed.set(true);
            return Flux.just(BUFFERS.wrap(new byte[LIMIT]), BUFFERS.wrap(new byte[] {1}));
        });
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .contentLength(LIMIT + 1L).body(body);
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block();
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
        assertTrue("declared oversize within the drain cap must be consumed", subscribed.get());
        assertTrue(responseBody(exchange).contains("请求体超过"));
    }

    /** Beyond the drain cap the transport break is accepted and disclosed: reject without reading. */
    public void testDeclaredOversizeBeyondDrainCapIsRejectedWithoutReading()
    {
        MockServerHttpRequest request = MockServerHttpRequest.post(PATH)
            .contentLength(16 * 1024 * 1024 + 1L)
            .body(Flux.defer(() -> Flux.error(new AssertionError("must not subscribe to body"))));
        assertRejected(MockServerWebExchange.from(request));
    }

    public void testMisreportedContentLengthCannotBypassActualByteLimit()
    {
        assertRejected(exchange(HttpMethod.POST, PATH, 1L,
            BUFFERS.wrap(new byte[LIMIT]), BUFFERS.wrap(new byte[1])));
    }

    public void testChunkedExceededLimitNeverInvokesDownstream()
    {
        assertRejected(exchange(HttpMethod.POST, PATH, null,
            BUFFERS.wrap(new byte[LIMIT]), BUFFERS.wrap(new byte[1])));
    }

    public void testOtherMethodsAndRoutesAreUntouched()
    {
        for (MockServerWebExchange exchange : new MockServerWebExchange[] {
            exchange(HttpMethod.POST, PATH + "/other", LIMIT + 1L),
            exchange(HttpMethod.GET, PATH, LIMIT + 1L)
        })
        {
            AtomicBoolean invoked = new AtomicBoolean();
            filter.filter(exchange, same -> {
                assertSame(exchange, same);
                invoked.set(true);
                return Mono.empty();
            }).block();
            assertTrue(invoked.get());
        }
    }

    public void testRegistrationPathVariantsCannotBypassGuard()
    {
        assertRejected(exchange(HttpMethod.POST, PATH + "/", LIMIT + 1L));
        assertRejected(exchange(HttpMethod.POST, PATH + ";v=1", LIMIT + 1L));
    }

    /**
     * P1 re-review, chained exactly like the reviewer's repro (real XSS filter wired behind
     * this filter): a registration body the XSS filter would rewrite — a cell value carrying
     * {@code <section>原值</section>} — must be refused by this filter with a 400 that names
     * the rewrite, and the downstream chain (and therefore the sanitizing rewrite itself) must
     * never run. The old implementation forwarded the body, XSS stripped the tags, and the
     * plan was registered with a value different from the user-confirmed one.
     */
    public void testTagLikeBodyIsRejectedBeforeSanitization()
    {
        byte[] original = utf8("{\"sheets\":[{\"values\":[[\"<section>原值</section>\"]]}]}");
        MockServerWebExchange exchange = jsonPostExchange(original);
        XssFilter xss = xssFilterWithEnabledConfig();
        AtomicBoolean sanitized = new AtomicBoolean();
        filter.filter(exchange, forwarded -> xss.filter(forwarded, next -> {
            sanitized.set(true);
            return Mono.empty();
        })).block(Duration.ofSeconds(5));
        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        assertTrue("400 must carry the explicit rewrite message", responseBody(exchange).contains("改写"));
        assertFalse("the XSS filter must never run: the rewrite must not happen at all", sanitized.get());
    }

    /**
     * P1 re-review: a body without any tag-like characters — Chinese text, integers, decimals —
     * must pass the rewrite pre-check untouched and reach the real XSS filter, whose forwarded
     * body stays byte-for-byte identical to the original input (clean() is a no-op on it).
     */
    public void testCleanBodyForwardsUnchangedThroughSanitization()
    {
        byte[] original = utf8("{\"workbookId\":1,\"branchId\":2,\"sheets\":"
            + "[{\"name\":\"中文表名\",\"values\":[[\"中文值123\",\"45.67\"]]}]}");
        MockServerWebExchange exchange = jsonPostExchange(original);
        XssFilter xss = xssFilterWithEnabledConfig();
        byte[][] forwarded = new byte[1][];
        filter.filter(exchange, replayed -> xss.filter(replayed, next ->
            DataBufferUtils.join(next.getRequest().getBody()).doOnNext(body -> {
                try
                {
                    forwarded[0] = new byte[body.readableByteCount()];
                    body.read(forwarded[0]);
                }
                finally
                {
                    DataBufferUtils.release(body);
                }
            }).then())).block(Duration.ofSeconds(5));
        assertNull("a clean body must not be rejected", exchange.getResponse().getStatusCode());
        assertEquals("forwarded length must match the original input", original.length, forwarded[0].length);
        for (int i = 0; i < original.length; i++)
        {
            assertEquals("forwarded body must be byte-for-byte identical at offset " + i,
                original[i], forwarded[0][i]);
        }
    }

    /**
     * P1 re-review: the rewrite rejection must be an explicit 400 JSON envelope naming the
     * rewrite, so the caller learns the request was refused instead of silently sanitized.
     */
    public void testRejectedRewriteCarriesExplicitMessage()
    {
        byte[] original = utf8("{\"sheets\":[{\"values\":[[\"<script>alert(1)</script>\"]]}]}");
        MockServerWebExchange exchange = jsonPostExchange(original);
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block(Duration.ofSeconds(5));
        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        String body = responseBody(exchange);
        assertTrue("rejection must explain the refused rewrite", body.contains("改写"));
        assertTrue("rejection must be a JSON error envelope", body.contains("\"code\":400"));
    }

    /**
     * P2 re-review, chained exactly like the repro (real XSS filter wired behind this filter):
     * the rewrite pre-check must decode strictly. The old lax {@code new String} decode replaced
     * the illegal sequence with U+FFFD before comparing, so the pre-check saw no change and
     * forwarded the original illegal bytes; the downstream XSS filter then re-encoded the
     * replacement characters into valid UTF-8 and the registration succeeded with a body the
     * backend's own UTF-8 parser would have refused. Now the body must be answered with a 400
     * that names the encoding problem, and the chain — the XSS filter included — must never run.
     */
    public void testIllegalUtf8BodyIsRejectedBeforeDownstream()
    {
        byte[] prefix = utf8("{\"sheets\":[{\"values\":[[\"");
        byte[] suffix = utf8("\"]]}]}");
        // Overlong NUL encoding 0xC0 0x80 inside a JSON string value: both bytes are malformed UTF-8.
        byte[] body = new byte[prefix.length + 2 + suffix.length];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        body[prefix.length] = (byte) 0xC0;
        body[prefix.length + 1] = (byte) 0x80;
        System.arraycopy(suffix, 0, body, prefix.length + 2, suffix.length);
        assertTrue("the crafted body must stay within the forwardable limit", body.length <= LIMIT);
        MockServerWebExchange exchange = jsonPostExchange(body);
        XssFilter xss = xssFilterWithEnabledConfig();
        AtomicBoolean xssInvoked = new AtomicBoolean();
        byte[][] forwardedAfterXss = new byte[1][];
        filter.filter(exchange, replayed -> {
            xssInvoked.set(true);
            return xss.filter(replayed, next ->
                DataBufferUtils.join(next.getRequest().getBody()).doOnNext(buffer -> {
                    try
                    {
                        forwardedAfterXss[0] = new byte[buffer.readableByteCount()];
                        buffer.read(forwardedAfterXss[0]);
                    }
                    finally
                    {
                        DataBufferUtils.release(buffer);
                    }
                }).then());
        }).block(Duration.ofSeconds(5));
        assertEquals("an illegal UTF-8 body must be rejected with 400", HttpStatus.BAD_REQUEST,
            exchange.getResponse().getStatusCode());
        String response = responseBody(exchange);
        assertTrue("the rejection must name the encoding problem", response.contains("UTF-8"));
        assertTrue("the rejection must be a JSON error envelope", response.contains("\"code\":400"));
        assertFalse("the XSS filter must never be invoked on an illegal UTF-8 body", xssInvoked.get());
        assertNull("no body may reach past the XSS filter", forwardedAfterXss[0]);
    }

    /** Real XSS filter with the enabled configuration, wired by reflection like the reviewer's repro. */
    private static XssFilter xssFilterWithEnabledConfig()
    {
        XssFilter xss = new XssFilter();
        XssProperties config = new XssProperties();
        config.setEnabled(true);
        config.setExcludeUrls(java.util.Collections.singletonList("/system/notice"));
        try
        {
            java.lang.reflect.Field field = XssFilter.class.getDeclaredField("xss");
            field.setAccessible(true);
            field.set(xss, config);
        }
        catch (ReflectiveOperationException ex)
        {
            throw new IllegalStateException("cannot wire XssProperties into XssFilter", ex);
        }
        return xss;
    }

    private static byte[] utf8(String text)
    {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static MockServerWebExchange jsonPostExchange(byte[] body)
    {
        return MockServerWebExchange.from(MockServerHttpRequest.post(PATH)
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .body(Flux.just(BUFFERS.wrap(body))));
    }

    private void assertRejected(MockServerWebExchange exchange)
    {
        filter.filter(exchange, forwarded -> Mono.error(new AssertionError("must not forward")))
            .block();
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, exchange.getResponse().getStatusCode());
    }

    private static String responseBody(MockServerWebExchange exchange)
    {
        return ((org.springframework.mock.http.server.reactive.MockServerHttpResponse) exchange.getResponse())
            .getBodyAsString().block();
    }

    private static MockServerWebExchange exchange(HttpMethod method, String path, Long length, DataBuffer... chunks)
    {
        MockServerHttpRequest.BodyBuilder request = MockServerHttpRequest.method(method, path);
        if (length != null)
        {
            request.contentLength(length);
        }
        else
        {
            request.header("Transfer-Encoding", "chunked");
        }
        return MockServerWebExchange.from(request.body(Flux.fromArray(chunks)));
    }
}
