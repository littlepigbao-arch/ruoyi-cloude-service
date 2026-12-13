package com.ruoyi.inventory.client;

/**
 * C909 单机清册上游客户端（8848 /api/v1/inventory909/**）。
 *
 * 与 C919 的 InventoryClient 分开：909 需要 X-Operator（登录用户）与流式下载，
 * 且错误按 909 契约映射（4xx 业务错误透传，5xx → 502，传输失败 → 503）。
 *
 * @author ruoyi
 */
public interface Inventory909Client
{
    /** 非下载类响应：状态码、Content-Type 与完整 JSON 字节体（体积由 max-json-bytes 限制）。 */
    class JsonResponse
    {
        public final int status;
        public final String contentType;
        public final byte[] body;

        public JsonResponse(int status, String contentType, byte[] body)
        {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        public boolean isSuccess()
        {
            return status >= 200 && status < 300;
        }
    }

    /**
     * 转发非下载请求。
     *
     * @param method HTTP 方法
     * @param subPath 909 服务内路径（如 /uploads、/jobs、/jobs/{id}、/healthz）
     * @param operator 当前登录用户（转发为 X-Operator；不读请求体 owner）
     * @param idempotencyKey 幂等键（可空，仅 POST /jobs）
     * @param contentType 请求体类型（multipart 原样透传 / application/json）
     * @param body 请求体字节（GET 传 null）
     */
    JsonResponse exchange(String method, String subPath, String operator, String idempotencyKey,
                          String contentType, byte[] body) throws Inventory909Exception;

    /**
     * 打开下载（流式，不把 ZIP 读进内存/JSON）。调用方负责 close。
     *
     * @param subPath 909 服务内路径（/jobs/{id}/download）
     * @param operator 当前登录用户（X-Operator）
     */
    Inventory909Download open(String subPath, String operator) throws Inventory909Exception;
}
