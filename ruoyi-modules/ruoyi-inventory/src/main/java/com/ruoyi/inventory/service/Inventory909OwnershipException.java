package com.ruoyi.inventory.service;

import com.ruoyi.inventory.client.Inventory909Exception;

/**
 * 909 归属校验异常：跨所有者/不存在一律 404（不暴露存在性，契约 §1），
 * 无登录态 401；归属存储不可用 503（不误判为业务拒绝）。
 *
 * @author ruoyi
 */
public class Inventory909OwnershipException extends Inventory909Exception
{
    public Inventory909OwnershipException(int status, String code, String message)
    {
        super(status, code, message);
    }

    public static Inventory909OwnershipException notFound()
    {
        return new Inventory909OwnershipException(404, "NOT_FOUND", "任务或文件不存在");
    }

    public static Inventory909OwnershipException unauthorized()
    {
        return new Inventory909OwnershipException(401, "UNAUTHORIZED", "需要登录后访问 909 单机清册");
    }

    public static Inventory909OwnershipException unavailable()
    {
        return new Inventory909OwnershipException(503, "SERVICE_UNAVAILABLE", "909 归属校验暂不可用，请稍后重试");
    }
}
