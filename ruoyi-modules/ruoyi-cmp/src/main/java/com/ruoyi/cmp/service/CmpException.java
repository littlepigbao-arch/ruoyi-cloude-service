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

    public CmpException(int httpStatus, String errorCode, String message)
    {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int getHttpStatus()
    {
        return httpStatus;
    }

    public String getErrorCode()
    {
        return errorCode;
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
}
