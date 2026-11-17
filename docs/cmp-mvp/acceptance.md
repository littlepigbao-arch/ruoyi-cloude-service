# CMP-MVP-01 Java 模块人工验收步骤

> 前提：Nacos/MySQL 可用，`sql/cmp_mvp.sql` 已由 DBA 在批准范围内执行，Python 运行时已按
> `docs/examples/cmp-mvp.example.json`（Python 工作区）装配启动，且 MinIO 环境变量已注入。
> 本批未自动执行任何一步——以下为人工操作清单。

## A. 启动与注册

1. `set CMP_NACOS_SERVER_ADDR=<nacos 地址>`（开发可省，默认 127.0.0.1:8848）
2. 启动 `ruoyi-cmp`（9302），Nacos 控制台确认 `ruoyi-cmp` 实例上线
3. 确认共享配置加载：`application-dev.yml` 数据源 + `ruoyi-cmp-dev.yml`（如已配）

## B. 上传与任务（契约 §6 A1-A6）

1. `POST /v1/documents`（multipart，字段 `file`）→ **201**，返回 `documentId`（`cmp-mvp-<32hex>`）、
   `sourceObjectKey = <documentId>/source.pdf`、`sizeBytes`、`sha256`、`uploadStatus=STORED`
2. 空文件 / 非 PDF / 超长文件名 → **400**；超大文件 → **413**
3. `GET /v1/documents?pageNum=1&pageSize=20` → **200** `{total, rows}`
4. `GET /v1/documents/{documentId}` → **200** `{document, latestJob}`；未知 ID → **404 DOCUMENT_NOT_FOUND**
5. `POST /v1/documents/{documentId}/parse-jobs`，体 `{"idempotencyKey":"page-session-0001"}` → **202**
   - 缺键/非法键 → **400**
   - 同键重放 → **202** 且 `cmpJobId` 与首访一致（不新建）
   - 同键不同文档 → **409 IDEMPOTENCY_CONFLICT**
6. `GET /v1/parse-jobs/{cmpJobId}` → **200**；未知 → **404 PARSE_JOB_NOT_FOUND**
7. `POST /v1/parse-jobs/{cmpJobId}/cancel` → **200**；Python 状态不允许时 → **409 CANCEL_NOT_ALLOWED**

## C. 结果核验（A7/A8/A9，MV06）

1. 任务 `nativeState=SUCCEEDED` 且四条件成立 → `GET /v1/documents/{documentId}/structure` → **200**
   `{structure, manifest:{key,sha256}, warnings}`
2. 任务 FAILED / 无 resultRef（IF03 形态）→ **409 RESULT_UNAVAILABLE**；进行中 → **409 RESULT_NOT_READY**
3. 篡改 manifest 字节或资产键 → **409 RESULT_INTEGRITY**（本地回环可改 `CMP_LOCAL_STORAGE_ROOT` 下文件验证）
4. `GET /v1/documents/{documentId}/assets/{assetId}` → **200** 字节流（image/png 等）；未知 assetId → **404**
5. `GET /v1/documents/{documentId}/source` → **200** + `Accept-Ranges: bytes`
   - 带 `Range: bytes=0-99` → **206** + `Content-Range: bytes 0-99/<size>`
   - 非法区间 → **416 RANGE_NOT_SATISFIABLE**

## D. 属性值（B1-B3）

1. `POST /v1/documents/{documentId}/property-values/preview` → **200**
   `{propertyId, businessObjectId, sectionIds, resolvedSectionIds, includeDescendants, itemCount, value}`
   - `includeDescendants=true` 时 resolvedSectionIds 含后代；block 按 order 升序、同 blockId 去重
   - text 逐字保留、table 含 rows、image 仅 assetId+受控引用
2. `POST /v1/documents/{documentId}/property-values` → **201** `{id, versionNo, value, itemCount, valueSha256, createdAt}`
   - 重复保存 `versionNo` 递增；旧版本可用 B3 复核未被改写
3. `GET /v1/documents/{documentId}/property-values?businessObjectId=..&propertyId=..` → **200** 按 versionNo 降序
   - `&version=N` 取指定版本；缺筛选 → **400**；版本不存在 → **404**

## E. 状态语义复核（§4.2）

1. 断开 Python 端口后创建/查询任务 → 记录 `syncState=UNKNOWN` + `errorCode=UPSTREAM_UNAVAILABLE`，
   页面/调用方不得展示为 FAILED；恢复后同键同体重放，Python 返回同一 jobId
2. UNKNOWN 后**不**自动重试、不换键盲发（首版无重试按钮）

## F. 已知边界

- 网关路由片段未合入前，外部 `/cmp/v1/**` 不可达（开发用 Vue2 代理 `/dev-api/cmp` 验证）
- `propertyId/businessObjectId` 演示绑定，正式清单接入后替换
- Python 对 RUNNING 任务的取消仅记录请求（CANCELLING），CMP 如实显示，不显示“已取消”
