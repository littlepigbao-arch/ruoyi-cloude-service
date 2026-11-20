package com.ruoyi.cmp.ai;

/**
 * AI 平台调用异常（TASK-CMP-AI-FILL-05）。
 *
 * 错误码语义（整次失败，保留已有草稿，页面可重试或继续人工）：
 * <ul>
 * <li>AI_FILL_TRANSPORT：连接失败/超时</li>
 * <li>AI_FILL_PROTOCOL：响应非 JSON、结构不符或超过大小上限</li>
 * <li>AI_FILL_NOT_CONFIGURED：AI 匹配地址或服务凭据未配置（保留人工入口）</li>
 * <li>AI_FILL_AUTH：平台返回 401/403 等服务鉴权失败（AG06，可辨识并保留人工入口）</li>
 * </ul>
 *
 * 日志只含错误码与尺寸，不含标题原文与响应内容（AF06 数据边界）。
 *
 * @author ruoyi
 */
public class CmpAiException extends Exception
{
    private final String errorCode;

    public CmpAiException(String errorCode, String message)
    {
        super(message);
        this.errorCode = errorCode;
    }

    public CmpAiException(String errorCode, String message, Throwable cause)
    {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public String getErrorCode()
    {
        return errorCode;
    }

    public static CmpAiException transport(String message)
    {
        return new CmpAiException("AI_FILL_TRANSPORT", message);
    }

    public static CmpAiException protocol(String message)
    {
        return new CmpAiException("AI_FILL_PROTOCOL", message);
    }

    public static CmpAiException notConfigured(String message)
    {
        return new CmpAiException("AI_FILL_NOT_CONFIGURED", message);
    }

    /** AG06：平台服务鉴权失败（401/403）。 */
    public static CmpAiException auth(String message)
    {
        return new CmpAiException("AI_FILL_AUTH", message);
    }
}
