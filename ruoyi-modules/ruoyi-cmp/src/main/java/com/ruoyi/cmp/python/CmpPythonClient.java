package com.ruoyi.cmp.python;

/**
 * Python pdf-parser 内部接口客户端（§5）
 *
 * @author ruoyi
 */
public interface CmpPythonClient
{
    /**
     * POST /internal/v1/pdf/parse-jobs
     *
     * @param idempotencyKey 头 Idempotency-Key（8-128 [A-Za-z0-9._-]）
     * @param bodyJson       体 {"documentId","source":{"bucket","objectKey","sha256"},"parseOptions"}
     * @return 合法 ParseJobView
     * @throws CmpPythonException 上游错误（状态 + Python error.code）
     */
    PythonJobView createParseJob(String idempotencyKey, String bodyJson) throws CmpPythonException;

    /**
     * GET /internal/v1/pdf/parse-jobs/{jobId}
     */
    PythonJobView getParseJob(String jobId) throws CmpPythonException;

    /**
     * **轻量状态查询**（TASK-CMP-READ-PERFORMANCE-04 §5.1）：同一端点、同一语义，
     * 但使用更短的连接/读取时限，保证 Java→Python 等待**短于**前端 10 秒，
     * 并留出数据库与返回开销。
     * <p>
     * 默认实现回落到 {@link #getParseJob(String)}，既有实现与测试无需改动；
     * 只有确有独立时限能力的实现（{@code HttpCmpPythonClient}）才覆盖它。
     * 不改变创建、取消或完整读取的既有时限。
     */
    default PythonJobView statusParseJob(String jobId) throws CmpPythonException
    {
        return getParseJob(jobId);
    }

    /**
     * POST /internal/v1/pdf/parse-jobs/{jobId}/cancel
     */
    PythonJobView cancelParseJob(String jobId) throws CmpPythonException;
}
