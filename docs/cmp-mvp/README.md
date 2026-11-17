# CMP-MVP-01 Java 模块（ruoyi-cmp）

> 2026-11-17｜接线契约：`docs/ai-collab/cmp-mvp-01/CONTRACT.md`（唯一共享定义）
> 状态：**MVP 首版**。本文件随代码一并交付，供联调与审查。

## 1. 模块定位

RuoYi-Cloud 新模块 `ruoyi-cmp`，对接 Python pdf-parser 内部接口，提供
PDF 上传 → 解析任务 → 结构/资产/源文件 → 属性值装配 的完整链路（契约 §6 表 A1-A9 / B1-B3）。

- 端口：**9302**（`ruoyi-system`=9201、`ruoyi-ai`=9301 之后顺排；启动前请再核冲突）
- 应用名：`ruoyi-cmp`
- 服务内路由：`/v1/**`（Controller `@RequestMapping("/v1")`）
- 外部路由：`/cmp/v1/**`（网关 `StripPrefix=1` → 服务 `/v1/**`）；**生产网关只交片段，未验证**（见 §6）

## 2. 接线一览

| 组件 | 类 | 说明 |
|---|---|---|
| 启动类 | `com.ruoyi.cmp.RuoYiCmpApplication` | `@EnableCustomConfig @EnableRyFeignClients @SpringBootApplication`（与 ruoyi-ai 同模式） |
| 配置 | `com.ruoyi.cmp.config.CmpProperties` | `cmp.*`：python.base-url、三桶名、storage.backend、upload.max-bytes、有界读取、超时 |
| 存储装配 | `com.ruoyi.cmp.config.CmpServiceConfig` | `cmp.storage.backend=local\|minio` 二选一；凭据仅取环境变量**名** |
| 对象存储 | `storage.ObjectStorage` 接口 | `LocalDirObjectStorage`（开发回环 root/bucket/key）/ `MinioObjectStorage`（io.minio 8.2.2） |
| Python 客户端 | `python.CmpPythonClient` 接口 | `HttpCmpPythonClient`（JDK HttpURLConnection，无新增依赖） |
| 服务 | `service.CmpUploadService` / `CmpParseJobService` / `CmpQueryService` / `CmpResultService` / `CmpPropertyValueService` / `CmpAssetService` | 见契约 §6 |
| 控制器 | `controller.CmpController` | `/v1/**`，A1-A9 / B1-B3 |
| Mapper | `mapper.Cmp*Mapper` + `resources/mapper/cmp/*.xml` | 三表；`classpath:mapper/**/*.xml` 由共享 `application-dev.yml` 统一扫描 |

## 3. 如何运行

前置（标准 RuoYi-Cloud 运行时依赖，本批均未启动/连接）：

1. Nacos（地址经 `CMP_NACOS_SERVER_ADDR` 注入；共享配置 `application-dev.yml` 提供数据源/mybatis 扫描）
2. MySQL（库实例与 `sql/cmp_mvp.sql` 执行范围需人工批准，**DDL 未执行**）
3. Python pdf-parser HTTP（`tools/run_cmp_runtime.py --api`，默认 `http://127.0.0.1:8100`）

本地开发（local 存储回环，不上 MinIO）：

```bash
set CMP_NACOS_SERVER_ADDR=127.0.0.1:8848
set CMP_STORAGE_BACKEND=local
set CMP_LOCAL_STORAGE_ROOT=G:/temp/cmp-mvp/storage
cd G:/code/agentExcel/ruoyi-cloude-service
mvn -o -pl ruoyi-modules/ruoyi-cmp -am -DskipTests compile
mvn -pl ruoyi-modules/ruoyi-cmp spring-boot:run
```

生产形态（minio）经 Nacos `ruoyi-cmp-dev.yml` 覆盖（见 `application-cmp.example.yml`），
并注入环境变量：`CMP_MINIO_ENDPOINT`、`CMP_MINIO_AK`、`CMP_MINIO_SK`（仅环境变量名进配置，无口令落盘）。

## 4. 环境变量名（全量）

| 变量 | 用途 | 默认 |
|---|---|---|
| `CMP_NACOS_SERVER_ADDR` | Nacos 注册/配置中心 | `127.0.0.1:8848` |
| `CMP_PYTHON_BASE_URL` | Python 内部接口基址 | `http://127.0.0.1:8100` |
| `CMP_STORAGE_BACKEND` | `local` / `minio` | `local` |
| `CMP_LOCAL_STORAGE_ROOT` | local 根目录 | `G:/temp/cmp-mvp/storage` |
| `CMP_SOURCE_BUCKET` / `CMP_STRUCTURE_BUCKET` / `CMP_ASSETS_BUCKET` | 三桶名 | `cmp-source` / `cmp-structured` / `cmp-assets` |
| `CMP_MINIO_ENDPOINT` | MinIO 端点 | 空（缺省且 backend=minio 时拒绝启动） |
| `CMP_MINIO_AK` / `CMP_MINIO_SK` | MinIO 凭据环境变量名 | 名固定，值由部署注入 |

## 5. 关键语义（与契约对齐）

- **源键**：`documentId = cmp-mvp-<32hex>`，`objectKey = documentId/source.pdf`（§3）
- **上传**：流式累计 size+SHA-256；独占创建不覆盖；失败残留不删，`upload_status=FAILED` 留痕
- **幂等**：A4 先持久化 CMP job 再调 Python；同 `idempotencyKey` 重放返回同一 CMP 记录；同键不同文档 409
- **同步状态**：超时/断网/5xx/响应不可解析 → `syncState=UNKNOWN`（**不代表任务失败**，绝不显示 FAILED）；
  4xx 明确拒绝 → 保持 `PENDING` 并记 `error_code`（§4.2/§5）
- **成功结果**：§4.3 四条同时成立才 `resultAvailable=true`；哈希漂移/键不符/资产键不符 → 409 `RESULT_INTEGRITY`；
  任务 FAILED/无正式引用（IF03 形态）→ 409 `RESULT_UNAVAILABLE`
- **属性值**：追加式版本（`version_no+1`，旧行不更新）；服务端装配，前端不得传正文/资产位置
- **A9**：`Accept-Ranges: bytes`；Range 合法 → 206 + `Content-Range`；非法 → 416 `RANGE_NOT_SATISFIABLE`

## 6. 明确申明（不越白名单）

- **网关未验证**：`gateway-route.snippet.yml` 仅为待批准片段；开发期以 CMP 专用代理（Vue2 侧 `/dev-api/cmp`）验证
- **DDL 未执行**：`sql/cmp_mvp.sql` 仅生成；真实库实例与执行范围待人工确认
- **真实 MinIO 未连接**：本批未连 9000/9001、未建桶、未改策略；local 回环仅写 `CMP_LOCAL_STORAGE_ROOT`
- **属性定义**：B 交付的 `propertyId/businessObjectId` 为演示绑定，正式清单由用户提供后替换

## 7. 测试

JUnit 3（`junit:junit:3.8.2`，与 ruoyi-ai 现有测试同型；本地离线仓库无 JUnit5/spring-boot-starter-test）。
全部使用内存 fake（mapper/storage/python client），不依赖 DB/H2/Spring 容器。

```bash
mvn -o -pl ruoyi-modules/ruoyi-cmp test -Dmaven.test.skip=false -DskipTests=false -Dmaven.test.skip.exec=false
```

覆盖：documentId/源键不变量、幂等重放/冲突、上游超时/5xx→UNKNOWN 非 FAILED（含 `com.sun.net.httpserver` 真实 503/超时回环）、
§4.3 四条/三类 409、§6.2 装配（父子/去重/排序/原文/表格/图片受控引用）、保存追加版本、Range 200/206/416、规范 JSON 稳定哈希。
