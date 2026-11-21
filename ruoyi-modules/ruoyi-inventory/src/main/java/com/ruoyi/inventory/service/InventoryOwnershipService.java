package com.ruoyi.inventory.service;

import com.ruoyi.common.core.utils.StringUtils;
import com.ruoyi.common.security.utils.SecurityUtils;
import com.ruoyi.inventory.domain.InventoryTaskOwner;
import com.ruoyi.inventory.mapper.InventoryTaskOwnerMapper;
import org.springframework.stereotype.Service;

/**
 * 任务归属服务：转发服务对所有用户共用同一个 8848 服务端密钥，
 * 任务级的账号隔离由本服务承担——提交时记录 owner，读取时校验。
 *
 * 判定规则：任务归属人本人，或超级管理员（RuoYi SecurityUtils.isAdmin）可访问；
 * 重复提交时核对归属——本人重试返回原任务，他人同键提交 403（拦下上游响应）；
 * 记录失败按“暂不可用”处理（提交方收到 503，重试沿用幂等键拿回同一任务再登记）。
 *
 * @author ruoyi
 */
@Service
public class InventoryOwnershipService
{
    public static final String KIND_JOB = "job";
    public static final String KIND_COMPARISON = "comparison";
    public static final String KIND_REFERENCE = "reference";

    private final InventoryTaskOwnerMapper mapper;

    public InventoryOwnershipService(InventoryTaskOwnerMapper mapper)
    {
        this.mapper = mapper;
    }

    /** 记录归属（幂等键重试返回同一任务 ID：重复记录不覆盖首次归属）。 */
    public void record(String taskId, String taskKind)
    {
        Long userId = currentUserId();
        if (userId == null)
        {
            throw new InventoryOwnershipException(false, "登录状态缺失，无法登记任务归属");
        }
        InventoryTaskOwner owner = new InventoryTaskOwner();
        owner.setTaskId(taskId);
        owner.setTaskKind(taskKind);
        owner.setUserId(userId);
        owner.setUserName(SecurityUtils.getUsername());
        try
        {
            mapper.insertIgnore(owner);
            InventoryTaskOwner existing = mapper.selectByTaskId(taskId);
            if (existing != null && !userId.equals(existing.getUserId()))
            {
                // 同一幂等键已归属其他账号：拦下上游响应（内含他账号任务状态），客户端换新键即得新任务
                throw new InventoryOwnershipException(true, "该任务标识已归属其他账号，请更换文件或参数重新提交");
            }
        }
        catch (InventoryOwnershipException e)
        {
            throw e;
        }
        catch (Exception e)
        {
            throw new InventoryOwnershipException(false, "任务归属登记失败，请重试");
        }
    }

    /** 校验当前用户可访问该任务；不可访问抛 403。 */
    public void requireOwner(String taskId, String taskKind)
    {

        Long userId = currentUserId();
        if (userId == null)
        {
            throw new InventoryOwnershipException(true, "需要登录后访问清册任务");
        }
        if (SecurityUtils.isAdmin(userId))
        {
            return;
        }
        InventoryTaskOwner owner;
        try
        {
            owner = mapper.selectByTaskId(taskId);
        }
        catch (Exception e)
        {
            throw new InventoryOwnershipException(false, "任务归属校验暂不可用，请稍后重试");
        }
        if (owner == null)
        {
            // 不存在归属记录 = 本服务启用归属校验前的任务或他平台任务：按不可访问处理
            throw new InventoryOwnershipException(true, "无权访问该清册任务");
        }
        if (!userId.equals(owner.getUserId()))
        {
            throw new InventoryOwnershipException(true, "无权访问他人的清册任务");
        }
        voidCheckKind(owner, taskKind);
    }

    /** 归属记录的种类与访问路径不一致视为拒绝（防止串种类访问）。 */
    private void voidCheckKind(InventoryTaskOwner owner, String taskKind)
    {
        if (StringUtils.isNotEmpty(owner.getTaskKind()) && !owner.getTaskKind().equals(taskKind))
        {
            throw new InventoryOwnershipException(true, "无权访问该清册任务");
        }
    }

    /** 生成请求引用的参考软件清册必须是当前用户自己上传的。 */
    public void requireOwnedReference(String referenceId)
    {
        requireOwner(referenceId, KIND_REFERENCE);
    }

    private static Long currentUserId()
    {
        try
        {
            return SecurityUtils.getUserId();
        }
        catch (Exception e)
        {
            return null;
        }
    }

}
