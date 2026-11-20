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
