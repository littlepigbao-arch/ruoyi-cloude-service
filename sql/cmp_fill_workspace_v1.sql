-- =====================================================================
-- TASK-CMP-FILL-WORKSPACE-07 增量迁移（MySQL 5.7 兼容）
--   1) cmp_fill_operation        填充批量操作登记（operationId 幂等）
--   2) cmp_property_value.cleared 清除标记（以列为准）
--
-- 【重要】本文件为生成物（GENERATED ONLY），未在任何数据库实例上执行。
--   现场执行前请按 DEPLOYMENT-INTRANET.md §3.2 做升级前检查，并由 DBA 手工执行。
--
-- 设计要点
--   * 幂等键 = operation_id（客户端生成）。逐项回执整体存于 result_json，
--     由 GET /documents/{id}/fill-operations/{operationId} 回查（AC19）。
--   * 5.7 兼容：无 CHECK 约束、无窗口函数、不用 JSON 类型（LONGTEXT）。
--   * 可重复执行：建表用 IF NOT EXISTS；加列前查 information_schema。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1) 批量操作登记
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cmp_fill_operation (
    operation_id    VARCHAR(64)  NOT NULL COMMENT '客户端操作编号（幂等键）',
    document_id     VARCHAR(64)  NOT NULL COMMENT '文档 ID',
    request_sha256  CHAR(64)     NOT NULL COMMENT '请求体规范化 SHA-256（同 ID 不同请求即拒绝）',
    claim_token     VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '本次登记标识（结算/删除按它判定，区分同内容两次登记）',
    state           VARCHAR(16)  NOT NULL COMMENT 'RUNNING / DONE',
    result_json     LONGTEXT     NULL     COMMENT '逐项回执 JSON（DONE 后有效）',
    created_at      DATETIME     NOT NULL COMMENT '登记时间',
    updated_at      DATETIME     NOT NULL COMMENT '最后更新',
    PRIMARY KEY (operation_id),
    KEY idx_cmp_fill_operation_doc (document_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='CMP 填充批量操作登记';

-- ---------------------------------------------------------------------
-- 1b) 已按早期版本建过 cmp_fill_operation 时补 claim_token（可重复执行）
--     请求摘要只能标识内容；同内容的两次登记必须靠 claim_token 区分，
--     否则旧请求能结算/删除他人重新登记的记录。
-- ---------------------------------------------------------------------
SET @claim_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'cmp_fill_operation'
       AND COLUMN_NAME = 'claim_token'
);
SET @ddl_claim := IF(@claim_exists = 0,
    'ALTER TABLE cmp_fill_operation ADD COLUMN claim_token VARCHAR(64) NOT NULL DEFAULT '''' COMMENT ''本次登记标识'' AFTER request_sha256',
    'SELECT ''cmp_fill_operation.claim_token 已存在，跳过'' AS note');
PREPARE stmt_claim FROM @ddl_claim;
EXECUTE stmt_claim;
DEALLOCATE PREPARE stmt_claim;

-- ---------------------------------------------------------------------
-- 2) 清除标记列（可重复执行）
--    旧行默认 0；清除行由工作台 CLEAR 写入 1，块集为空即释放占用。
-- ---------------------------------------------------------------------
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'cmp_property_value'
       AND COLUMN_NAME = 'cleared'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE cmp_property_value ADD COLUMN cleared TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''清除标记（1=清除行）'' AFTER version_no',
    'SELECT ''cmp_property_value.cleared 已存在，跳过'' AS note');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------
-- 升级前检查（执行迁移前人工确认）
-- ---------------------------------------------------------------------
-- SELECT COUNT(*) AS total_rows FROM cmp_property_value;
-- SELECT COUNT(*) AS v1_rows FROM cmp_property_value WHERE value_json NOT LIKE '%cmp-property-value-2%'
--                                                  AND value_json NOT LIKE '%cmp-property-value-3%';
-- SHOW CREATE TABLE cmp_property_value\G

-- ---------------------------------------------------------------------
-- 回退（仅在确认无 v3 数据残留时执行；回退前必须导出 fill-workspace 结果）
-- ---------------------------------------------------------------------
-- DROP TABLE IF EXISTS cmp_fill_operation;
-- ALTER TABLE cmp_property_value DROP COLUMN cleared;
