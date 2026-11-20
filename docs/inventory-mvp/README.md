# 单机清册接入（ruoyi-inventory）

> 状态：**MVP 首版**。前端页面（Vue2 移植）+ Java 转发服务，对接内网 8848 清册 Python 服务。
> 交付记录随代码走，供联调与审查。

## 1. 模块定位

RuoYi-Cloud 新模块 `ruoyi-inventory`，转发内网 8848 清册服务（`/api/v1/inventory/**`）的两条链路：

- **生成**：`POST /references`（参考软件清册）→ `POST /jobs` → `GET /jobs/{id}` → `POST /jobs/{id}/continue` → `GET /jobs/{id}/download`
- **差异比较**：`POST /comparisons`（multipart，两份成品附件 1）→ `GET /comparisons/{id}` → `GET /comparisons/{id}/download`

- 端口：**9303**（cmp=9302 之后顺排；启动前请再核冲突）
- 应用名：`ruoyi-inventory`
- 服务内路由：`/v1/**`
- 外部路由：`/inventory/v1/**`（网关 `StripPrefix=1`）；**生产网关只交片段，未验证**（见 §6）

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
- 任务归属（FE07：账号间任务查询/下载限制）目前由 8848 服务按 API Key 维度隔离；
  双账号验证需现场进行。

## 4. 如何运行

前置：

1. Nacos（地址沿用 `CMP_NACOS_SERVER_ADDR` 注入）
2. 内网 8848 清册服务可达；`INVENTORY_API_KEY` 注入本服务环境
3. 菜单：执行 `sql/inventory_mvp.sql`（或在「系统管理-菜单管理」按其内容登记）

本地启动：

```bash
set INVENTORY_UPSTREAM_URL=http://127.0.0.1:8848
set INVENTORY_API_KEY=<8848 的服务端密钥>
java -jar ruoyi-modules/ruoyi-inventory/target/ruoyi-modules-inventory.jar
```

上游健康检查：`GET http://127.0.0.1:9303/v1/healthz` → 8848 `/api/v1/inventory/healthz`。

## 5. 前端对应（ruoyi-cloude-vue2）

- 页面：`src/views/inventory/index.vue`（菜单 component 填 `inventory/index`）
- API 客户端：`src/api/inventory/inventoryClient.js`（独立 axios 实例，baseURL `/dev-api/inventory`）
- 纯逻辑：`src/api/inventory/idempotency.js`、`statusText.js`（Node .cjs 测试：`tests/inventory/inventory-logic.cjs`）
- 开发代理：`vue.config.js` 在通用 `/dev-api` 规则之前加了
  `/dev-api/inventory → INVENTORY_PROXY_TARGET || http://127.0.0.1:8848`（pathRewrite 剥前缀并补
  `/api/v1/inventory`），便于 Java 未启动时前端直连演示服务联调

## 6. 未验证项（现场复验）

- 网关路由片段（`gateway-route.snippet.yml`）未合入 Nacos，`/inventory/**` 生产链路未验证
- 真实 8848 报表接口（api 模式）与 MinIO 存储未验证；演示以 demo 模式样例数据为准
- 双账号任务归属（FE07）、网关/Java/8848 三处上传总上限核对（multipart max-request-size=150MB）
- Word 正文（启用 word 配置时需 `config_as_of`、`software_no_device_count` 必填）未验证
