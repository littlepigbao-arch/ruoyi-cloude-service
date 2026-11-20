package com.ruoyi.inventory.service;

/**
 * 任务归属校验异常：Controller 捕获后转 403/503 JSON（R 形状，前端信封可读 msg）。
 *
 * @author ruoyi
 */
public class InventoryOwnershipException extends RuntimeException
{
    /** true = 明确拒绝（非本人任务）；false = 归属系统暂不可用（记录/查询失败） */
    private final boolean forbidden;

    public InventoryOwnershipException(boolean forbidden, String message)
    {
        super(message);
        this.forbidden = forbidden;
    }

    public boolean isForbidden()
    {
        return forbidden;
    }
}
