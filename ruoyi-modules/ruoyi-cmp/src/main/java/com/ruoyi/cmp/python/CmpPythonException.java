package com.ruoyi.cmp.python;

/**
 * Python 内部接口调用异常
 *
 * 携带 HTTP 状态与 Python error.code，由服务层按契约 §5 映射为 CMP 上游码。
 *
 * @author ruoyi
 */
public class CmpPythonException extends Exception
{
    /** 响应体无法解析（HTTP 状态不可用或 JSON 非法） */
    public static final int STATUS_PROTOCOL = -1;

    /** 连接失败 / 超时 */
    public static final int STATUS_TRANSPORT = -2;

    private final int httpStatus;
    private final String errorCode;
    private final String traceId;

    public CmpPythonException(int httpStatus, String errorCode, String message, String traceId)
    {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.traceId = traceId;
    }

    public CmpPythonException(int httpStatus, String errorCode, String message, String traceId, Throwable cause)
    {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.traceId = traceId;
    }

    public int getHttpStatus()
    {
        return httpStatus;
    }

    public String getErrorCode()
    {
        return errorCode;
    }

    public String getTraceId()
    {
        return traceId;
    }
}
