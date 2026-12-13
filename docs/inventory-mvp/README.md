# 单机清册接入（ruoyi-inventory）

> 状态：**MVP 首版**。前端页面（Vue2 移植）+ Java 转发服务，对接内网 8848 清册 Python 服务。
> 交付记录随代码走，供联调与审查。

## 1. 模块定位

RuoYi-Cloud 新模块 `ruoyi-inventory`，转发内网 8848 清册服务（`/api/v1/inventory/**`）的两条链路：

- **生成**：`POST /references`（参考软件清册）→ `POST /jobs` → `GET /jobs/{id}` → `POST /jobs/{id}/continue` → `GET /jobs/{id}/download`
- **差异比较**：`POST /comparisons`（multipart，同类型的两份清册，附件 1–4）→ `GET /comparisons/{id}` → `GET /comparisons/{id}/download`

- 端口：**9303**（cmp=9302 之后顺排；启动前请再核冲突）
- 应用名：`ruoyi-inventory`
- 服务内路由：`/v1/**`（Controller `@RequestMapping("/v1")`，前端 URL 含 `/v1`）
- 外部路由：`/inventory/v1/**`（网关 `StripPrefix=1`，无需 RewritePath）；**生产网关只交片段，未验证**（见 §6）
- 上游路由：`/api/v1/inventory/**`（8848 服务固定前缀，由 HttpInventoryClient 拼接）

## 2. 接线一览

| 组件 | 类 | 说明 |
|---|---|---|
| 启动类 | `com.ruoyi.inventory.RuoYiInventoryApplication` | `@EnableCustomConfig @EnableRyFeignClients @SpringBootApplication`（与 cmp 同模式） |
| 配置 | `config.InventoryProperties` | `inventory.upstream.*`：base-url、api-prefix、api-key-env、超时、JSON 上限 |
| 装配 | `config.InventoryServiceConfig` | 构造 `HttpInventoryClient` |
| 上游客户端 | `client.InventoryClient` 接口 | `HttpInventoryClient`（JDK HttpURLConnection，无新增依赖） |
| 控制器 | `controller.InventoryController` | `/v1/**` 全部端点，上游响应原样透传 |

## 3. 密钥与安全

- **X-API-Key 由服务端保管**：配置只写环境变量名 `inventory.upstream.api-key-env`（默认
  `INVENTORY_API_KEY`），运行时 `System.getenv` 读取；浏览器侧只见平台登录态（Bearer）。
- 平台登录态在本服务按 RuoYi-Cloud 网关既有鉴权链路校验（`ruoyi-common-security`）。

### 3.1 任务归属（FE07 服务端部分，已实现）

所有用户共用一个 8848 服务端密钥，账号级隔离由 `inventory_task_owner` 表承担：

- **提交登记**：`POST /v1/jobs`、`POST /v1/comparisons`、`POST /v1/references` 在上游 2xx
  后解析响应里的 `job_id` / `comparison_id` / `file_id`，记录 owner（当前登录用户）；
  登记失败返回 503——重试沿用幂等键拿回同一任务再登记，不产生重复任务。
- **读取校验**：`GET /v1/jobs/{id}`、`continue`、`download` 与比较的 status/download
  前校验 owner（本人或超管 `SecurityUtils.isAdmin`），非本人 403（`{"code":403,"msg":...}`）。
- **重复提交核对**：`insertIgnore` 后回查归属——本人重试沿用幂等键返回原任务（202）；
  他人同键提交 403（拦下上游响应，不泄漏他账号任务状态），客户端换新键后即得新任务。
- **同键跨种类**：生成与比较的任务 ID 同源于幂等键，归属表主键为
  `(task_kind, task_id)`——同一账号复用同一键做两类任务时归属互不覆盖，
  两条任务的查询都放行（集成测试 `sameKeyAcrossKindsIsIndependent`）。
- **下载重定向**：上游 200 直传文件。上游 302 且已配置 `INVENTORY_DOWNLOAD_ORIGIN` 时，由 Java 读取可信 MinIO 源并流式返回比对报告。
  比对报告未配置下载源时返回 502，浏览器始终通过若依下载。生成清册的 ZIP 在未配置下载源时仍沿用既有 302 行为。
- **fail-closed**：无归属记录的历史任务/他平台任务一律 403；引用的参考软件清册
  （`previous_software_id`）须为本账号上传，否则 403。
- 身份来源与生产一致：网关注入 `user_id` 头 → `HeaderInterceptor` → `SecurityUtils`。
- 测试：`InventoryOwnershipIntegrationTest`（H2 内存库 + 上游替身，双账号校验、重复提交及下载）
  + `InventoryPresignedDownloadTest`（可信存储源下载）+ `TaskJsonTest`（ID 提取），
  回退归属校验后相关用例按预期失败。
- **现场待办**：真实网关 + MySQL 上跑双账号验收（账号 A 提交，账号 B 查询/下载被拒）。


## 4. 如何运行

前置：

1. Nacos（地址沿用 `CMP_NACOS_SERVER_ADDR` 注入）
2. 内网 8848 清册服务可达；`INVENTORY_API_KEY` 注入本服务环境
3. 菜单：执行 `sql/inventory_mvp.sql`（或在「系统管理-菜单管理」按其内容登记）

本地启动：

```bash
set INVENTORY_UPSTREAM_URL=http://127.0.0.1:8848
set INVENTORY_API_KEY=<8848 的服务端密钥>
set INVENTORY_DOWNLOAD_ORIGIN=<MinIO 预签名地址的协议、主机和端口>
java -jar ruoyi-modules/ruoyi-inventory/target/ruoyi-modules-inventory.jar
```

上游健康检查：`GET http://127.0.0.1:9303/v1/healthz` → 8848 `/api/v1/inventory/healthz`。

## 5. 前端对应（ruoyi-cloude-vue2）

- 页面：`src/views/inventory/index.vue`（菜单 component 填 `inventory/index`）
- API 客户端：`src/api/inventory/inventoryClient.js`（独立 axios 实例，baseURL `/dev-api/inventory`，URL 含 `/v1`）
- 纯逻辑：`src/api/inventory/idempotency.js`、`statusText.js`（Node .cjs 测试：`tests/inventory/inventory-logic.cjs`）
- 开发代理：`vue.config.js` 在通用 `/dev-api` 规则之前加了
  `/dev-api/inventory/v1/** → 9303 /v1/**`（pathRewrite 剥 `/dev-api/inventory`，与网关 StripPrefix=1 行为一致）

## 6. 未验证项（现场复验）

- 网关路由片段（`gateway-route.snippet.yml`）未合入 Nacos，`/inventory/**` 生产链路未验证
- 真实 8848 报表接口（api 模式）与 MinIO 存储未验证；演示以 demo 模式样例数据为准
- 双账号任务归属（FE07）的服务端逻辑已实现并有集成测试；**真实平台双账号验收待现场**
- 网关/Java/8848 三处上传总上限核对（multipart max-request-size=150MB）
- Word 正文（启用 word 配置时需 `config_as_of`、`software_no_device_count` 必填）未验证
