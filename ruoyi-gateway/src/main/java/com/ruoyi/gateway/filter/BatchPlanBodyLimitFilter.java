package com.ruoyi.gateway.filter;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import com.ruoyi.common.core.utils.html.EscapeUtil;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Bound batch-plan registration before the XSS filter can buffer and transform the body.
 *
 * D1 acceptance: an oversize request must be answered with a 413 that the browser actually
 * receives. Rejecting while the client is still uploading leaves the inbound body unread, the
 * connection then breaks with a reset and the client loses the response ("Failed to fetch").
 *
 * The body is therefore consumed chunk by chunk with strict one-chunk-at-a-time backpressure:
 *
 * <ul>
 * <li>Bodies within {@link #MAX_BODY_BYTES} (4 MiB, inclusive) are aggregated and replayed into
 * the existing filter chain. This aggregation cap is the only buffering this filter performs.</li>
 * <li>Once the body is known to exceed the wire limit — by a chunk crossing it, or by the
 * declared Content-Length — nothing is aggregated or copied any more: every further chunk is
 * dropped and released immediately, only counted against a drain budget of
 * {@link #drainByteCapBytes} bytes and {@link #drainTimeCapNanos} nanoseconds (measured from the
 * moment the oversize was determined). The time budget is enforced actively: entering drain mode
 * arms a deadline ({@code takeUntilOther}) that terminates the body stream when it fires, so a
 * client that stalls mid-upload (sends no further chunks but keeps the connection open) is cut
 * off at the budget instead of holding the request open forever. The per-chunk nanoTime check
 * remains as a second guard for a client still pushing data. A client that finishes uploading
 * within the budget keeps the connection intact and receives the 413 cleanly.</li>
 * <li>A client still pushing past the drain budget triggers {@link DrainBudgetExceededException},
 * consumption is aborted and the 413 is attempted anyway; on this extreme path the transport may
 * break mid-upload before the response arrives (no budget permits consuming bodies that large).</li>
 * <li>A declared Content-Length beyond the drain byte budget is rejected without reading at all —
 * the same disclosed transport break applies.</li>
 * </ul>
 *
 * Rewrite pre-check (P1 re-review): registration on this route must persist exactly what the
 * user confirmed, byte for byte. The downstream XSS filter silently rewrites every JSON body
 * through {@link EscapeUtil#clean} (an HTMLFilter pass that strips tag-like text, e.g. a cell
 * value {@code <section>原值</section>} would be registered as {@code 原值}), so the confirmed
 * value and the stored value could diverge. Therefore, once a body has passed the size check
 * but before it is forwarded into the chain, it is compared against its {@link EscapeUtil#clean}
 * result; any body the HTMLFilter would change is rejected with a 400 naming the rewrite. On
 * this route the XSS filter consequently never rewrites anything: forwarded bodies are already
 * known to be clean() fixpoints, so the sanitization pass is a byte-for-byte no-op for them.
 *
 * Strict UTF-8 gate (P2 re-review): that pre-check decodes the body strictly (REPORT actions,
 * no replacement) before comparing. A lax decode would swap malformed sequences for U+FFFD in
 * the decoded copy only — the pre-check would see no change, the original illegal bytes would
 * be forwarded, and the XSS filter's lax decode and re-encode would turn them into valid UTF-8
 * carrying U+FFFD, registering a body the backend's own UTF-8 parser would have refused. The
 * gate applies only to the forwardable path (within the wire limit and past the size check);
 * oversize rejections answer 413 without decoding.
 */
@Component
public class BatchPlanBodyLimitFilter implements GlobalFilter, Ordered
{
    // Keep this wire limit aligned with the AI registration endpoint's pre-parse limit.
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    /**
     * Drain budget, in bytes, for the oversize portion dropped after the wire limit is exceeded.
     * Package-visible and non-final so tests can inject a small budget; production keeps 16 MiB.
     */
    long drainByteCapBytes = 16 * 1024 * 1024;

    /**
     * Drain budget, in nanoseconds (monotonic {@link System.nanoTime} clock), measured from the
     * moment the body was first known to exceed the wire limit. Enforced both actively — an
     * armed deadline terminates the body stream when it fires, even if the client never sends
     * another chunk — and per chunk as a second guard. Package-visible and non-final so tests
     * can inject a small budget; production keeps 10 seconds.
     */
    long drainTimeCapNanos = 10_000_000_000L;

    private static final byte[] REJECT_BODY =
        "{\"code\":413,\"msg\":\"请求体超过 4 MiB 上限，请缩小后重试\"}".getBytes(StandardCharsets.UTF_8);

    private static final byte[] REWRITE_REJECT_BODY =
        "{\"code\":400,\"msg\":\"请求体包含将被安全过滤改写的字符，登记拒绝\"}".getBytes(StandardCharsets.UTF_8);

    private static final byte[] NON_UTF8_REJECT_BODY =
        "{\"code\":400,\"msg\":\"请求体不是有效的 UTF-8 编码，登记拒绝\"}".getBytes(StandardCharsets.UTF_8);

    private static final PathPattern REGISTRATION_PATH = registrationPath();

    private static PathPattern registrationPath()
    {
        PathPatternParser parser = new PathPatternParser();
        parser.setMatchOptionalTrailingSeparator(true);
        return parser.parse("/ai/agent/batch-plans");
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain)
    {
        ServerHttpRequest request = exchange.getRequest();
        if (!HttpMethod.POST.equals(request.getMethod())
            || !REGISTRATION_PATH.matches(request.getPath().pathWithinApplication()))
        {
            return chain.filter(exchange);
        }
        // A declared body this large can never be drained within the byte budget; answering
        // without reading breaks the upload mid-flight, which is disclosed for this extreme path.
        long declared = request.getHeaders().getContentLength();
        if (declared > drainByteCapBytes)
        {
            return reject(exchange);
        }
        // Read the body once, one chunk at a time, and decide only after consumption: answering
        // while the client is still uploading resets the connection before the 413 reaches the
        // browser or the dev proxy.
        //
        // takeUntilOther(drainDeadlineSignal) is the active enforcement of the drain time
        // budget: the deadline stays pending for healthy requests (it neither emits nor
        // completes, so nothing is cut short), and once armed it fires after the budget and
        // cancels the body stream — draining then ends through the normal finish() path with
        // the 413 sent intact, exactly as if the client had finished in budget. doOnError
        // releases the aggregated head on read failures (the error keeps propagating), and
        // doOnCancel covers every cancellation path, deadline-triggered ones included (the
        // cancellation originates upstream of the hooks, below takeUntilOther).
        Consumption consumption = new Consumption(declared, drainByteCapBytes, drainTimeCapNanos);
        return request.getBody()
            .concatMap(consumption::accept, 1)
            .doOnDiscard(DataBuffer.class, DataBufferUtils::release)
            .doOnError(error -> consumption.releaseAggregated())
            .doOnCancel(consumption::releaseAggregated)
            .takeUntilOther(consumption.drainDeadlineSignal())
            .then(Mono.defer(consumption::finish))
            .doFinally(signal -> consumption.cancelDeadline())
            .onErrorResume(DrainBudgetExceededException.class, budget -> Mono.just(Boolean.FALSE))
            .flatMap(forward -> {
                if (!forward)
                {
                    return reject(exchange);
                }
                // Rewrite pre-check, after the size check passed and before anything is
                // forwarded. First a strict UTF-8 decode (P2 re-review): a lax decode here
                // would already replace malformed sequences with U+FFFD, so an illegal body
                // would look unchanged, get forwarded, and be re-encoded into valid UTF-8 by
                // the downstream XSS filter — a body the backend's own UTF-8 parser would
                // have refused. Then the clean() comparison: a body the downstream XSS
                // filter's EscapeUtil.clean would change would be registered with a value
                // different from the one the user confirmed, so it is refused here instead —
                // the chain (and the rewrite itself) never runs.
                String bodyStr = strictUtf8(consumption.forwardBytes);
                if (bodyStr == null)
                {
                    return rejectNonUtf8(exchange);
                }
                if (!EscapeUtil.clean(bodyStr).equals(bodyStr))
                {
                    return rejectRewritten(exchange);
                }
                return chain.filter(exchange.mutate().request(replay(exchange, request, consumption.forwardBytes)).build());
            });
    }

    /**
     * Per-request consumption state: aggregates the forwardable head of the body, then — once
     * the body is known to exceed the wire limit — counts and drops the remaining chunks until
     * the body ends or the drain budget is exhausted. Entering drain mode arms an active
     * deadline that terminates the body stream after the time budget, even when the client
     * stalls and never sends another chunk. Confined to the reactive signal chain of a single
     * request; never shared between requests.
     */
    private static final class Consumption
    {
        private final List<DataBuffer> aggregated = new ArrayList<>();
        private final long drainByteCapBytes;
        private final long drainTimeCapNanos;
        /** Trigger for the body stream's takeUntilOther; fires once the drain deadline expires. */
        private final Sinks.Empty<Void> drainDeadline = Sinks.empty();
        /** Guards the single arming of the deadline (subscription time or drain-entry time). */
        private final AtomicBoolean deadlineArmed = new AtomicBoolean();
        /** The scheduled deadline task, disposed when the body ends before the deadline fires. */
        private volatile Disposable deadlineTask;
        private volatile long aggregatedBytes;
        private volatile long discardedBytes;
        private volatile long drainStartedAtNanos;
        private volatile boolean draining;
        private volatile byte[] forwardBytes;

        Consumption(long declared, long drainByteCapBytes, long drainTimeCapNanos)
        {
            this.drainByteCapBytes = drainByteCapBytes;
            this.drainTimeCapNanos = drainTimeCapNanos;
            if (declared > MAX_BODY_BYTES)
            {
                // The header alone proves the body oversize: drain from the first chunk on.
                draining = true;
                drainStartedAtNanos = System.nanoTime();
            }
        }

        Mono<Void> accept(DataBuffer chunk)
        {
            if (draining)
            {
                return discard(chunk);
            }
            if (chunk.readableByteCount() == 0)
            {
                DataBufferUtils.release(chunk);
                return Mono.empty();
            }
            if (aggregatedBytes + chunk.readableByteCount() > MAX_BODY_BYTES)
            {
                // First proof that the body exceeds the wire limit: give up aggregation (the
                // buffered head is released, never copied) and drain the tail chunk by chunk.
                releaseAggregated();
                draining = true;
                drainStartedAtNanos = System.nanoTime();
                armDeadline();
                return discard(chunk);
            }
            synchronized (this)
            {
                aggregated.add(chunk);
                aggregatedBytes += chunk.readableByteCount();
            }
            return Mono.empty();
        }

        /**
         * The deadline trigger handed to the body stream's {@code takeUntilOther}: pending for
         * healthy requests (never emits, never completes, so nothing is cut short), firing once
         * the armed deadline expires. Arming is deferred to subscription time so a declared
         * oversize (already draining before the first chunk) starts its countdown immediately.
         */
        Mono<Void> drainDeadlineSignal()
        {
            return Mono.defer(() -> {
                armDeadline();
                return drainDeadline.asMono();
            });
        }

        /**
         * Arms the active drain deadline exactly once, counting down the remaining time budget
         * from the moment drain mode began. Idempotent and guarded: subscription-time arming
         * covers a declared oversize, drain-entry arming (from {@link #accept}) covers an
         * oversize detected mid-stream — never both.
         */
        void armDeadline()
        {
            if (!draining || !deadlineArmed.compareAndSet(false, true))
            {
                return;
            }
            long remaining = drainTimeCapNanos - (System.nanoTime() - drainStartedAtNanos);
            deadlineTask = Mono.delay(Duration.ofNanos(Math.max(0L, remaining)))
                .subscribe(tick -> drainDeadline.tryEmitEmpty(),
                    error -> drainDeadline.tryEmitError(error));
        }

        /** Releases the armed timer when the body ended before the deadline; no-op after firing. */
        void cancelDeadline()
        {
            Disposable task = deadlineTask;
            if (task != null)
            {
                task.dispose();
            }
        }

        /** Drops one oversize chunk and enforces the drain budget; never aggregates or copies. */
        private Mono<Void> discard(DataBuffer chunk)
        {
            try
            {
                discardedBytes += chunk.readableByteCount();
                if (discardedBytes > drainByteCapBytes)
                {
                    return Mono.error(new DrainBudgetExceededException(
                        "Oversize body drained beyond the byte budget: " + discardedBytes + " > " + drainByteCapBytes));
                }
                if (System.nanoTime() - drainStartedAtNanos > drainTimeCapNanos)
                {
                    return Mono.error(new DrainBudgetExceededException(
                        "Oversize body drained beyond the time budget of " + drainTimeCapNanos + "ns"));
                }
                return Mono.empty();
            }
            finally
            {
                DataBufferUtils.release(chunk);
            }
        }

        /** Called once the body ended: copy the forwardable head, or report a drained reject. */
        private Mono<Boolean> finish()
        {
            if (draining)
            {
                // The client finished uploading within the budget: the 413 can be sent intact.
                return Mono.just(Boolean.FALSE);
            }
            return Mono.fromSupplier(this::copyAggregated);
        }

        private Boolean copyAggregated()
        {
            synchronized (this)
            {
                try
                {
                    byte[] bytes = new byte[(int) aggregatedBytes];
                    int offset = 0;
                    for (DataBuffer buffer : aggregated)
                    {
                        int count = buffer.readableByteCount();
                        buffer.read(bytes, offset, count);
                        offset += count;
                        DataBufferUtils.release(buffer);
                    }
                    aggregated.clear();
                    forwardBytes = bytes;
                    return Boolean.TRUE;
                }
                catch (RuntimeException ex)
                {
                    releaseAggregated();
                    throw ex;
                }
            }
        }

        private void releaseAggregated()
        {
            synchronized (this)
            {
                for (DataBuffer buffer : aggregated)
                {
                    DataBufferUtils.release(buffer);
                }
                aggregated.clear();
            }
        }
    }

    /**
     * Dedicated signal that the drain budget (bytes or time) is exhausted: consumption of the
     * oversize body is aborted and the filter answers 413 instead (the transport may break).
     */
    private static final class DrainBudgetExceededException extends RuntimeException
    {
        private DrainBudgetExceededException(String message)
        {
            super(message);
        }
    }

    private static ServerHttpRequest replay(ServerWebExchange exchange, ServerHttpRequest request, byte[] bytes)
    {
        return new ServerHttpRequestDecorator(request)
        {
            @Override
            public HttpHeaders getHeaders()
            {
                HttpHeaders headers = new HttpHeaders();
                headers.putAll(super.getHeaders());
                headers.remove(HttpHeaders.TRANSFER_ENCODING);
                headers.setContentLength(bytes.length);
                return headers;
            }

            @Override
            public Flux<DataBuffer> getBody()
            {
                return bytes.length == 0 ? Flux.empty()
                    : Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
            }
        };
    }

    /** 413 with an explicit message; called only after the inbound body was consumed or abandoned. */
    private static Mono<Void> reject(ServerWebExchange exchange)
    {
        return respond(exchange, HttpStatus.PAYLOAD_TOO_LARGE, REJECT_BODY);
    }

    /**
     * 400 with an explicit message, refusing a body the downstream XSS filter would rewrite;
     * called only after the inbound body was consumed and the rewrite was proven by the
     * {@link EscapeUtil#clean} pre-check, before the chain (and the rewrite itself) runs.
     */
    private static Mono<Void> rejectRewritten(ServerWebExchange exchange)
    {
        return respond(exchange, HttpStatus.BAD_REQUEST, REWRITE_REJECT_BODY);
    }

    /**
     * 400 with an explicit message, refusing a body that is not valid UTF-8; called only after
     * the inbound body was consumed and the strict decode failed, before the chain runs.
     */
    private static Mono<Void> rejectNonUtf8(ServerWebExchange exchange)
    {
        return respond(exchange, HttpStatus.BAD_REQUEST, NON_UTF8_REJECT_BODY);
    }

    /**
     * Strict UTF-8 decode of the forwardable bytes (P2 re-review): every malformed or truncated
     * sequence is reported ({@link CodingErrorAction#REPORT}) instead of being replaced with
     * U+FFFD, so an illegal body is rejected here rather than being forwarded and silently
     * re-encoded into valid UTF-8 by the downstream XSS filter — a body the backend's own UTF-8
     * parser would have refused. A fresh decoder per call: charset decoders are stateful and
     * this filter handles requests concurrently. Returns {@code null} when the bytes are not
     * valid UTF-8.
     */
    private static String strictUtf8(byte[] bytes)
    {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try
        {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        }
        catch (CharacterCodingException ex)
        {
            return null;
        }
    }

    private static Mono<Void> respond(ServerWebExchange exchange, HttpStatus status, byte[] body)
    {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().setContentLength(body.length);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    @Override
    public int getOrder()
    {
        return -101; // After authorization (-200), before XSS (-100).
    }
}
