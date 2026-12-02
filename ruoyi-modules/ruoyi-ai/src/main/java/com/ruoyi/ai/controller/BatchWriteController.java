package com.ruoyi.ai.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ruoyi.ai.agent.BatchWriteService;
import com.ruoyi.ai.agent.WriteManifest;
import com.ruoyi.common.core.domain.R;
import com.ruoyi.common.security.utils.SecurityUtils;
import java.io.IOException;
import javax.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

/** Controlled batch transport: application identity, ordered dispatch, receipts, and plan management. */
@RestController
@RequestMapping("/ai/agent")
public class BatchWriteController {
    private final BatchWriteService batches;
    public BatchWriteController(BatchWriteService batches){this.batches=batches;}
    @PostMapping(value="/batch-plans", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> register(HttpServletRequest req) throws IOException {
        long user = user();
        return R.ok(batches.registerPlan(body(req, BatchRequestBody.MAX_PLAN_BYTES), user));
    }
    @PostMapping(value="/batch-plans/resolve-create", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> resolvePlan(HttpServletRequest req) throws IOException {
        long user = user();
        return R.ok(batches.resolvePlanCreation(body(req, 4096), user));
    }
    @GetMapping("/batch-plans/{planId}")
    public R<?> plan(@PathVariable String planId) {
        return R.ok(batches.getPlan(planId, user()));
    }
    @GetMapping("/batch-plans")
    public R<?> plans(@RequestParam long workbookId, @RequestParam long branchId,
                      @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int pageSize) {
        return R.ok(batches.listPlans(workbookId, branchId, user(), page, pageSize));
    }
    @PostMapping(value="/batch-plans/{planId}/sheets/{sheetIndex}", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> nextSheet(@PathVariable String planId, @PathVariable int sheetIndex, HttpServletRequest req) throws IOException {
        long user = user();
        return R.ok(batches.continuePlan(planId, sheetIndex, body(req, 4096), user));
    }
    @PostMapping(value="/batch-plans/{planId}/cancel", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> cancelPlan(@PathVariable String planId, HttpServletRequest req) throws IOException {
        return R.ok(batches.cancelPlan(planId, user(), body(req, 4096)));
    }
    @PostMapping(value="/batch-writes", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> create(HttpServletRequest req) throws IOException {
        long user = user();
        return R.ok(batches.createFromHttp(body(req, BatchRequestBody.MAX_PLAN_BYTES), user));
    }
    @PostMapping(value="/batch-writes/resolve-create", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> resolveCreate(HttpServletRequest req) throws IOException {
        long user = user();
        return R.ok(batches.resolveBatchCreation(body(req, BatchRequestBody.MAX_PLAN_BYTES + 1024), user));
    }
    @PostMapping(value="/effects/{effectId}/batches/{batchIndex}/claim", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> claim(@PathVariable String effectId, @PathVariable int batchIndex, HttpServletRequest req) throws IOException {
        long user = user();
        ObjectNode payload = body(req, 4096);
        WriteManifest.requireTransport(payload);
        if (batchIndex < 0) throw new IllegalArgumentException("BATCH_ORDER_INVALID");
        return R.ok(batches.claimBatch(effectId, batchIndex, user, payload));
    }
    @PostMapping(value="/effects/{effectId}/batches/{batchIndex}/receipt", consumes=MediaType.APPLICATION_JSON_VALUE)
    public R<?> receipt(@PathVariable String effectId, @PathVariable int batchIndex, HttpServletRequest req) throws IOException {
        long user = user();
        ObjectNode payload = body(req, BatchRequestBody.MAX_PLAN_BYTES);
        WriteManifest.requireTransport(payload);
        if (batchIndex < 0) throw new IllegalArgumentException("BATCH_ORDER_INVALID");
        return R.ok(batches.receiptBatch(effectId, batchIndex, user, payload));
    }
    private static ObjectNode body(HttpServletRequest request, int cap) throws IOException {
        return BatchRequestBody.read(request.getInputStream(), request.getContentLengthLong(), cap);
    }
    private static long user() {
        Long user = SecurityUtils.getUserId();
        if (user == null || user <= 0) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }
    @GetMapping("/effects/{effectId}/batches") public R<?> batches(@PathVariable String effectId){return R.ok(batches.view(effectId,SecurityUtils.getUserId()));}
    /** Reconcile only verifies UNKNOWN batches against server state; a client can never declare a rollback here. */
    @PostMapping("/effects/{effectId}/reconcile") public R<?> reconcile(@PathVariable String effectId,@RequestBody ObjectNode req){return R.ok(batches.reconcile(effectId,SecurityUtils.getUserId(),req));}
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    @ExceptionHandler(BatchRequestBody.TooLarge.class)
    public R<?> tooLarge(){return R.fail(413,"BATCH_REQUEST_TOO_LARGE");}
    @ExceptionHandler(IllegalArgumentException.class) public R<?> badRequest(IllegalArgumentException e){return R.fail(409,e.getMessage());}
}
