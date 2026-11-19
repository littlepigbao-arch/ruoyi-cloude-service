package com.ruoyi.cmp.service;

/**
 * CMP 业务异常：HTTP 状态 + 机器错误码
 *
 * @author ruoyi
 */
public class CmpException extends Exception
{
    private final int httpStatus;
    private final String errorCode;
    /** TASK-CMP-UX-IMPORT-02：可选结构化附加信息（如占用冲突明细），默认 null。 */
    private final Object data;

    public CmpException(int httpStatus, String errorCode, String message)
    {
        this(httpStatus, errorCode, message, null);
    }

    public CmpException(int httpStatus, String errorCode, String message, Object data)
    {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.data = data;
    }

    public int getHttpStatus()
    {
        return httpStatus;
    }

    public String getErrorCode()
    {
        return errorCode;
    }

    public Object getData()
    {
        return data;
    }

    public static CmpException badRequest(String code, String message)
    {
        return new CmpException(400, code, message);
    }

    public static CmpException unprocessable(String code, String message)
    {
        return new CmpException(422, code, message);
    }

    public static CmpException notFound(String code, String message)
    {
        return new CmpException(404, code, message);
    }

    public static CmpException conflict(String code, String message)
    {
        return new CmpException(409, code, message);
    }

    /** 带结构化附加信息的冲突（占用冲突需附冲突块与所有者，供页面定位）。 */
    public static CmpException conflict(String code, String message, Object data)
    {
        return new CmpException(409, code, message, data);
    }
}
