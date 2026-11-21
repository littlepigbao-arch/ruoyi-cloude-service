-- =====================================================================
-- 单机清册菜单（inventory-mvp）
-- 依据 sql/ry_20260417.sql 的 sys_menu 列序：
--   menu_id, menu_name, parent_id, order_num, path, component, query, route_name,
--   is_frame, is_cache, menu_type, visible, status, perms, icon,
--   create_by, create_time, update_by, update_time, remark
-- menu_id 沿用 cmp 的 2002/2003 之后的空段；执行前请按现场库核对未占用。
-- 与 cmp 的做法一致（运行库手工登记 / getRouters 动态下发），此文件只是登记凭据。
-- =====================================================================

-- 目录：单机清册（顶级目录，排在“系统管理”等之后）
insert into sys_menu values('2004', '单机清册', '0', '5', 'inventory', null, '', '', 1, 0, 'M', '0', '0', '', 'clipboard', 'admin', sysdate(), '', null, '单机清册目录');

-- 菜单：清册工作台（component 对应前端 src/views/inventory/index.vue）
insert into sys_menu values('2005', '清册工作台', '2004', '1', 'workbench', 'inventory/index', '', '', 1, 0, 'C', '0', '0', 'inventory:workspace:view', 'form', 'admin', sysdate(), '', null, '单机清册工作台菜单');

-- 2. 任务归属表：提交时记录 owner（解析上游返回的 job_id / comparison_id / file_id），
--    状态/继续/下载前按若依账号校验；转发服务共用一个 8848 服务端密钥，
--    任务级的归属隔离由本表承担（FE07 双账号验收依据）。
CREATE TABLE IF NOT EXISTS inventory_task_owner (
    task_id    VARCHAR(64) NOT NULL COMMENT '任务ID job_id / comparison_id / file_id（UUID）',
    task_kind  VARCHAR(16) NOT NULL COMMENT '任务种类 job / comparison / reference',
    user_id    BIGINT      NOT NULL COMMENT '归属用户ID',
    user_name  VARCHAR(64) NULL COMMENT '归属用户名（审计）',
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    -- 生成与比较的任务 ID 同源于幂等键（canonical_id）：同一账号复用同一键时
    -- 两类任务各自登记，互不覆盖，因此主键必须含 task_kind
    PRIMARY KEY (task_kind, task_id),
    KEY idx_inv_owner_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='单机清册任务归属表';
