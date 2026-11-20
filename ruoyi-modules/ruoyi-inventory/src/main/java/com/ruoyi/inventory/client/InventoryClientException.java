package com.ruoyi.inventory.client;

/**
 * 清册上游调用异常。
 *
 * @author ruoyi
 */
public class InventoryClientException extends RuntimeException
{
    private final String code;

    public InventoryClientException(String code, String message, Throwable cause)
    {
        super(message, cause);
        this.code = code;
    }

    public String getCode()
    {
        return code;
    }
}
