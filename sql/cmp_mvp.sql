-- =====================================================================
-- CMP-MVP-01 数据表定义（cmp_document / cmp_parse_job / cmp_property_value）
-- 依据接线契约 CONTRACT.md §2
--
-- 【重要】本文件仅为生成物（GENERATED ONLY），未在任何数据库实例上执行。
-- 真实联调需单独确认库实例与执行范围，经批准后由 DBA 手工执行。
-- 时间列统一 DATETIME；JSON 大字段用 LONGTEXT（MVP 不引入新数据库/插件）。
-- 字符集 utf8mb4，引擎 InnoDB（与 RuoYi 既有表一致）。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 2.1 文档表：一上传一不可变记录
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cmp_document (
    id                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键（雪花/自增）',
    document_id       VARCHAR(64)  NOT NULL COMMENT '文档ID cmp-mvp-<32hex>',
    display_name      VARCHAR(255) NOT NULL COMMENT '原文件名（仅展示，不参与键）',
    source_bucket     VARCHAR(255) NOT NULL COMMENT '源桶（服务端配置）',
    source_object_key VARCHAR(900) NOT NULL COMMENT '源对象键 恒为 cmp-mvp-<32hex>/source.pdf',
    -- 唯一性用前缀索引：utf8mb4 下 VARCHAR(900) 全列索引 = 3600 字节，超过 InnoDB 3072 字节上限。
    -- CMP 源键长度恒为 <documentId>/source.pdf（≤75 字符），191 前缀足以保证唯一性。
    source_object_key_uk VARCHAR(191) GENERATED ALWAYS AS (source_object_key) VIRTUAL COMMENT '源键唯一性前缀（生成列）',
    size_bytes        BIGINT       NOT NULL COMMENT '字节数（上传实算）',
    sha256            CHAR(64)     NOT NULL COMMENT 'SHA-256 hex（上传实算；FAILED 残留为已接收字节的摘要）',
    upload_status     VARCHAR(16)  NOT NULL COMMENT 'STORED / FAILED（失败残留不删）',
    created_at        DATETIME     NOT NULL COMMENT '创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cmp_document_id (document_id),
    UNIQUE KEY uk_cmp_document_key (source_object_key_uk)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='CMP 文档表';

-- ---------------------------------------------------------------------
-- 2.2 解析任务表：CMP 请求与 Python 原生任务的双状态
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cmp_parse_job (
    id                       BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    cmp_job_id               VARCHAR(40)  NOT NULL COMMENT 'CMP 请求ID cmpj-<32hex>',
    document_id              VARCHAR(64)  NOT NULL COMMENT '逻辑外键 -> cmp_document.document_id',
    parse_options_json       TEXT         NOT NULL COMMENT '规范化选项（服务端固定）',
    options_sha256           CHAR(64)     NOT NULL COMMENT '规范选项 SHA-256',
    idempotency_key          VARCHAR(128) NOT NULL COMMENT '幂等键（8-128 [A-Za-z0-9._-]）',
    python_job_id            VARCHAR(35)  NULL COMMENT 'pj-<32hex>；上游 5xx/超时后为 NULL',
    native_state             VARCHAR(16)  NULL COMMENT 'Python 原生状态原样保存',
    sync_state               VARCHAR(16)  NOT NULL COMMENT 'CMP 同步状态 PENDING/SYNCED/UNKNOWN',
    result_manifest_key      VARCHAR(900) NULL COMMENT 'publishedManifestKey',
    result_manifest_sha256   CHAR(64)     NULL COMMENT 'publishedManifestSha256',
    result_ref_job_id        VARCHAR(35)  NULL COMMENT 'resultRef.jobId',
    result_ref_attempt_no    INT          NULL COMMENT 'resultRef.attemptNo',
    error_code               VARCHAR(40)  NULL COMMENT 'Python error.code 或 CMP 上游码',
    error_message            VARCHAR(500) NULL COMMENT '脱敏文案',
    created_at               DATETIME     NOT NULL COMMENT '创建时间',
    updated_at               DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cmp_parse_job_cmp (cmp_job_id),
    UNIQUE KEY uk_cmp_parse_job_idem (idempotency_key),
    KEY idx_cmp_parse_job_doc (document_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='CMP 解析任务表';

-- ---------------------------------------------------------------------
-- 2.3 属性值表：追加式版本，不更新旧行
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cmp_property_value (
    id                    BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    business_object_id    VARCHAR(64)  NOT NULL COMMENT '外部业务对象 ID',
    property_id           VARCHAR(64)  NOT NULL COMMENT '属性定义 ID',
    document_id           VARCHAR(64)  NOT NULL COMMENT '源文档',
    result_ref_job_id     VARCHAR(35)  NOT NULL COMMENT '核验通过的正式结果 jobId',
    result_ref_attempt_no INT          NOT NULL COMMENT '核验通过的正式结果 attemptNo',
    manifest_sha256       CHAR(64)     NOT NULL COMMENT '保存时核验的 manifest 字节哈希',
    section_ids_json      TEXT         NOT NULL COMMENT '已解析章节集合（含后代展开，排序）JSON',
    include_descendants   TINYINT(1)   NOT NULL COMMENT '请求原值',
    value_json            LONGTEXT     NOT NULL COMMENT '服务端装配的 value（§7 形状）',
    value_sha256          CHAR(64)     NOT NULL COMMENT 'value_json 规范化 SHA-256',
    version_no            INT          NOT NULL COMMENT '同 (business_object_id, property_id) 递增',
    created_at            DATETIME     NOT NULL COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_cmp_prop_value_ver (business_object_id, property_id, version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='CMP 属性值表';
