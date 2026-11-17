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
     * POST /internal/v1/pdf/parse-jobs/{jobId}/cancel
     */
    PythonJobView cancelParseJob(String jobId) throws CmpPythonException;
}
