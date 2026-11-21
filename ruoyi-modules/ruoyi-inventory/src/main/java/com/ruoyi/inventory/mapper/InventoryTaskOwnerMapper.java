package com.ruoyi.inventory.mapper;

import com.ruoyi.inventory.domain.InventoryTaskOwner;
import org.apache.ibatis.annotations.Param;

/**
 * 任务归属 Mapper（幂等记录：同任务重复提交时保留首次归属）。
 * 主键 (task_kind, task_id)：job 与 comparison 的任务 ID 同源于幂等键，
 * 同一键跨种类的归属互不覆盖。
 *
 * @author ruoyi
 */
public interface InventoryTaskOwnerMapper
{
    /** 记录归属；同种类同任务已存在时不覆盖（幂等键重试返回同一任务，归属不变）。 */
    int insertIgnore(InventoryTaskOwner owner);

    /** 按种类 + 任务ID查询归属记录；不存在返回 null。 */
    InventoryTaskOwner selectByTask(@Param("taskId") String taskId, @Param("taskKind") String taskKind);
}
