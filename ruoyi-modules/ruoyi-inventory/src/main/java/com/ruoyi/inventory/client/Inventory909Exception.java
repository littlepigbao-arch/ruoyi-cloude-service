package com.ruoyi.inventory.client;

import java.util.Collections;
import java.util.Map;

/**
 * 909 链路统一异常：携带对外 HTTP 状态与契约错误码（code/message/role/details）。
 *
 * 映射（见 docs/909-P2平台接口契约.md §3）：
 *   400 INVALID_PARAM / FILE_TOO_LARGE      请求或上传不合法
 *   401 UNAUTHORIZED                        无登录态（X-Operator 缺失）
 *   404 NOT_FOUND                           任务/文件不存在或跨所有者
 *   502 UPSTREAM_ERROR / BAD_RESPONSE       上游 5xx 或不可解析响应
 *   503 NOT_CONFIGURED / UPSTREAM_UNAVAILABLE 未配置、超时或连接失败
 *
 * @author ruoyi
 */
public class Inventory909Exception extends RuntimeException
{
    private final int status;
    private final String code;
    private final String role;
    private final Map<String, Object> details;

    public Inventory909Exception(int status, String code, String message)
    {
        this(status, code, message, null, null, null);
    }

    public Inventory909Exception(int status, String code, String message, Throwable cause)
    {
        this(status, code, message, null, null, cause);
    }

    public Inventory909Exception(int status, String code, String message, String role,
                                 Map<String, Object> details)
    {
        this(status, code, message, role, details, null);
    }

    public Inventory909Exception(int status, String code, String message, String role,
                                 Map<String, Object> details, Throwable cause)
    {
        super(message, cause);
        this.status = status;
        this.code = code;
        this.role = role;
        this.details = details == null ? Collections.<String, Object>emptyMap() : details;
    }

    public int getStatus()
    {
        return status;
    }

    public String getCode()
    {
        return code;
    }

    public String getRole()
    {
        return role;
    }

    public Map<String, Object> getDetails()
    {
        return details;
    }
}
