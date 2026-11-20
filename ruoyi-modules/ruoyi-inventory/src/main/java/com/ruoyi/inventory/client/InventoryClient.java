package com.ruoyi.inventory.client;

/**
 * 单机清册上游客户端接口（8848 清册 Python 服务的 /api/v1/inventory/**）。
 *
 * 实现负责：X-API-Key（服务端保管）、Idempotency-Key 透传、multipart 流转发、
 * 上游 302/直传两种下载形态。Controller 只关心结果流。
 *
 * @author ruoyi
 */
public interface InventoryClient
{
    /** 转发结果：状态码、响应头（子集）与字节体（下载可能为空流）。 */
    class Result
    {
        public final int status;
        public final String contentType;
        public final String contentDisposition;
        /** 上游 302 时的下载地址（MinIO 短时 URL）；空 = 直传字节。 */
        public final String location;
        public final byte[] body;

        public Result(int status, String contentType, String contentDisposition, String location, byte[] body)
        {
            this.status = status;
            this.contentType = contentType;
            this.contentDisposition = contentDisposition;
            this.location = location;
            this.body = body;
        }

        public static Result redirect(String location)
        {
            return new Result(302, null, null, location, null);
        }
    }

    /**
     * 通用转发。
     *
     * @param method HTTP 方法
     * @param subPath 服务内路径（如 /jobs、/comparisons），实现内部拼上游前缀
     * @param idempotencyKey 幂等键（可空，POST /jobs 与 POST /comparisons 必带）
     * @param contentType 请求体类型（JSON / multipart；GET 传 null）
     * @param body 请求体字节（multipart 原样流；GET 传 null）
     * @param download true = 下载请求（放宽读时限，兼容上游 302/直传）
     */
    Result exchange(String method, String subPath, String idempotencyKey,
                    String contentType, byte[] body, boolean download) throws InventoryClientException;
}
