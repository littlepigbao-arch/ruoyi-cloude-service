package com.ruoyi.inventory.domain;

import java.util.Date;

/**
 * 单机清册任务归属记录（inventory_task_owner 行）。
 *
 * @author ruoyi
 */
public class InventoryTaskOwner
{
    /** 任务ID job_id / comparison_id / file_id（UUID） */
    private String taskId;

    /** 任务种类 job / comparison / reference */
    private String taskKind;

    /** 归属用户ID */
    private Long userId;

    /** 归属用户名（审计） */
    private String userName;

    /** 记录时间 */
    private Date createdAt;

    public String getTaskId()
    {
        return taskId;
    }

    public void setTaskId(String taskId)
    {
        this.taskId = taskId;
    }

    public String getTaskKind()
    {
        return taskKind;
    }

    public void setTaskKind(String taskKind)
    {
        this.taskKind = taskKind;
    }

    public Long getUserId()
    {
        return userId;
    }

    public void setUserId(Long userId)
    {
        this.userId = userId;
    }

    public String getUserName()
    {
        return userName;
    }

    public void setUserName(String userName)
    {
        this.userName = userName;
    }

    public Date getCreatedAt()
    {
        return createdAt;
    }

    public void setCreatedAt(Date createdAt)
    {
        this.createdAt = createdAt;
    }
}
