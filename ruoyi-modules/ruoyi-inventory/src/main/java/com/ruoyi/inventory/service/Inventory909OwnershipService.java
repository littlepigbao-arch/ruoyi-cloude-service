package com.ruoyi.inventory.service;

import com.ruoyi.common.security.utils.SecurityUtils;
import com.ruoyi.inventory.client.Inventory909Exception;
import com.ruoyi.inventory.domain.InventoryTaskOwner;
import com.ruoyi.inventory.mapper.InventoryTaskOwnerMapper;
import org.springframework.stereotype.Service;

/**
 * 909 任务/文件归属服务（Java 侧二次校验）。
 *
 * 复用既有 inventory_task_owner 表与 InventoryTaskOwnerMapper，不改表结构、不改 C919 语义：
 * 909 使用独立 task_kind（job909 / file909），与 C919 的 job/comparison/reference 互不覆盖。
 *
 * 判定规则（对照 909 契约 §1）：跨所有者与不存在一律 404，不暴露任务是否存在；
 * 不做超管旁路（Python 上游以 X-Operator 为归属，超管也不会拿到他人任务）。
 * 身份只取若依登录态，绝不读请求体 owner。
 *
 * @author ruoyi
 */
@Service
public class Inventory909OwnershipService
{
    public static final String KIND_JOB = "job909";
    public static final String KIND_FILE = "file909";

    private final InventoryTaskOwnerMapper mapper;

    public Inventory909OwnershipService(InventoryTaskOwnerMapper mapper)
    {
        this.mapper = mapper;
    }

    /** 当前登录用户ID（X-Operator 取值）；未登录抛 401。 */
    public String requireOperator()
    {
        Long userId = currentUserId();
        if (userId == null)
        {
            throw Inventory909OwnershipException.unauthorized();
        }
        return String.valueOf(userId);
    }

    /** 登记上传文件归属（重复登记保留首次归属）。 */
    public void recordFile(String fileId)
    {
        record(fileId, KIND_FILE);
    }

    /** 登记任务归属（幂等重放沿用原归属）。 */
    public void recordJob(String jobId)
    {
        record(jobId, KIND_JOB);
    }

    /** 查询任务前校验：非本人/不存在 → 404。 */
    public void requireJobOwned(String jobId)
    {
        requireOwner(jobId, KIND_JOB);
    }

    /** 下载前校验：非本人/不存在 → 404。 */
    public void requireFileOwned(String fileId)
    {
        requireOwner(fileId, KIND_FILE);
    }

    /** 提交任务引用的每个 file_id 都必须是当前用户上传的。 */
    public void requireFilesOwned(Iterable<String> fileIds)
    {
        for (String fileId : fileIds)
        {
            requireFileOwned(fileId);
        }
    }

    private void record(String taskId, String taskKind)
    {
        Long userId = currentUserId();
        if (userId == null)
        {
            throw Inventory909OwnershipException.unauthorized();
        }
        InventoryTaskOwner owner = new InventoryTaskOwner();
        owner.setTaskId(taskId);
        owner.setTaskKind(taskKind);
        owner.setUserId(userId);
        owner.setUserName(SecurityUtils.getUsername());
        try
        {
            mapper.insertIgnore(owner);
            InventoryTaskOwner existing = mapper.selectByTask(taskId, taskKind);
            if (existing != null && !userId.equals(existing.getUserId()))
            {
                // 同一 909 任务/文件已归属其他账号：不把归属信息暴露给当前调用方。
                throw Inventory909OwnershipException.notFound();
            }
        }
        catch (Inventory909Exception e)
        {
            throw e;
        }
        catch (Exception e)
        {
            throw Inventory909OwnershipException.unavailable();
        }
    }

    private void requireOwner(String taskId, String taskKind)
    {
        Long userId = currentUserId();
        if (userId == null)
        {
            throw Inventory909OwnershipException.unauthorized();
        }
        InventoryTaskOwner owner;
        try
        {
            owner = mapper.selectByTask(taskId, taskKind);
        }
        catch (Exception e)
        {
            throw Inventory909OwnershipException.unavailable();
        }
        if (owner == null || !userId.equals(owner.getUserId()))
        {
            throw Inventory909OwnershipException.notFound();
        }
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
