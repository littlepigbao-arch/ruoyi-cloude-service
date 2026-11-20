package com.ruoyi.inventory.mapper;

import com.ruoyi.inventory.domain.InventoryTaskOwner;

/**
 * 任务归属 Mapper（幂等记录：同任务重复提交时保留首次归属）。
 *
 * @author ruoyi
 */
public interface InventoryTaskOwnerMapper
{
    /** 记录归属；任务已存在时不覆盖（幂等键重试返回同一任务，归属不变）。 */
    int insertIgnore(InventoryTaskOwner owner);

    /** 按任务ID查询归属记录；不存在返回 null。 */
    InventoryTaskOwner selectByTaskId(String taskId);
}
