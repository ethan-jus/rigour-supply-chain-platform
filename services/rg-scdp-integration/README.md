# Integration 集成迁移服务

> 平台级协同规则见 [`../../docs/TEAM_DEVELOPMENT_GUIDE.md`](../../docs/TEAM_DEVELOPMENT_GUIDE.md)，完整边界见 [`../../docs/SERVICE_BOUNDARIES.md`](../../docs/SERVICE_BOUNDARIES.md)。

## 服务卡片

| 项目 | 内容 |
|---|---|
| Spring 应用名 | `rigour-integration-migration-service` |
| 端口 | `26882` |
| Schema | `rigour_integration` |
| 数据主写者 | Integration |
| 运行手册 | [`docs/INTEGRATION_DATABASE_RUNTIME.md`](../../docs/INTEGRATION_DATABASE_RUNTIME.md) |
| 第三方协议 | [`docs/DHB_API_CONTRACT.md`](../../docs/DHB_API_CONTRACT.md) |
| 只读查询接口审计 | [`docs/DHB_READ_ONLY_QUERY_INTERFACE_AUDIT_20260825.md`](../../docs/DHB_READ_ONLY_QUERY_INTERFACE_AUDIT_20260825.md) |

## 负责什么

- 外部系统连接器和供应商协议适配。
- Secret 引用解析、认证、超时、重试、限流、分页和错误码转换。
- Raw Landing、同步任务/批次、增量游标、死信、对账和归一化事件。
- 订货宝、飞书等外部系统的调用隔离；下游领域服务只接收内部 API/事件。

订货宝唯一外部适配器是 `DhbClientAdapter`。账号、密码、API Key 和 Token 不能进入业务服务、Portal、数据库明文或日志。
本轮订货宝只作为只读来源系统，适配器只允许已审计的查询函数；本平台 CRM、ERP、Order
自己的新增、编辑、作废、审核等业务写操作继续归各领域服务，不反向写订货宝。

## 不负责什么

- 不拥有订单中心的内部订单主状态、履约状态或库存状态。
- 不提供员工浏览器登录，不把第三方账号密码当作 Portal 登录凭据。
- 不让 Portal 直接调用订货宝，也不把第三方管理端卡片当作同步接口。
- 不读取或写入 IAM、订单、ERP 等其他 Schema。

## 入口与契约

| 接口 | 用途 |
|---|---|
| `GET/POST/PUT /api/v1/integration/dhb/connectors` | 租户级连接配置 |
| `POST /api/v1/integration/dhb/connectors/{id}/test` | 使用 Secret 做连接测试，不返回 Token |
| `GET/POST/PUT /api/v1/integration/dhb/sync-tasks` | 同步任务控制面 |
| `POST /api/v1/integration/dhb/products/{connectorId}/query` | 商品域：查询订货宝商品 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/query` | 订单域：查询订货宝订单列表 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/{orderNumber}/content` | 订单域：查询订单明细 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/shipments/query` | 订单域：调用 `getShipsList` 查询出库/发货单列表 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/shipments/{shipmentNumber}/content` | 订单域：调用 `getShipsContent` 查询出库/发货单详情 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/{orderNumber}/wait-ships` | 订单域：调用 `getWaitShips` 查询指定订单物流快照 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/returns/query` | 订单域：调用 `getReturnsList` 查询退货单列表 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/returns/{returnNumber}/content` | 订单域：调用 `getReturnsContent` 查询退货单明细 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/receipts/query` | 订单域：调用 `getReceiptsList` 查询收款单列表 |
| `POST /api/v1/integration/dhb/orders/{connectorId}/payments/query` | 订单域：调用 `getPaymentList` 查询付款单列表 |
| `POST /api/v1/integration/dhb/orders/sync-tasks/{taskId}/run` | 订单域：手动执行订单拉取 |
| `GET /api/v1/integration/dhb/orders/mirrors` | 订单域：查询订单镜像 |
| `GET /api/v1/integration/dhb/sync-logs` | 同步诊断日志 |
| `GET /internal/v1/integration/dhb/sync-targets` | 仅供 Order Center 调度器发现启用订单同步目标；不经过 Gateway |
| `GET /api/v1/integration/feishu/import-bundles` | 飞书导入批次历史，返回执行状态；不暴露本地文件路径 |
| `POST /api/v1/integration/feishu/import-bundles/preflight` | 飞书导出 xlsx 批次预检，落原始行和附件引用 |
| `POST /api/v1/integration/feishu/import-bundles/{batchId}/runs` | 飞书导入批次执行领域投影；缺内部映射的行保留为待处理 |

这些接口必须经过 Gateway，并使用可信 `tenantId` 与 Integration 权限。同步完成后，订单中心通过内部导入契约或事件接收数据；该契约不得携带外部凭据。

每个订货宝连接器只自动维护一个 `ORDER` 同步任务，任务编码为 `DHB_ORDER_DEFAULT`。创建连接器时在同一事务内创建；启用已有连接器时自动补齐；历史启用连接器由 Flyway V4 补齐。Portal 的“新增扩展任务”仅用于后续商品、发货、收款等对象类型，订单任务不需要人工重复创建。

## 数据与 Secret

- Schema：`rigour_integration`；Flyway 由 `integration-migrator` 账号执行，应用使用 `integration-app` 账号。
- 主要表：`integration_dhb_connector`、`integration_sync_task`、`integration_raw_landing`、`integration_sync_run`、`integration_sync_checkpoint`、`integration_dead_letter`、`integration_outbox_event`。
- `auth_secret_ref` 只保存如 `env://RIGOUR_DHB_DEV` 的引用；Secret Resolver 只存在于 Integration。
- 连接测试和同步日志只返回稳定错误码、批次、耗时和脱敏消息。

## 代码位置

```text
integration-api/                 # 可供跨服务依赖的版本化契约
integration-client/              # 一整轮同步使用的连接器租约公共客户端
integration-migration-service/
├── api/controller/              # 入站 HTTP
├── application/                 # 同步用例和出站端口
└── infrastructure/
    ├── dhb/              # 订货宝唯一外部适配器
    └── persistence/             # rigour_integration 持久化
```

新增供应商时先搜索现有连接器和 Secret Resolver；不能在订单、ERP 或 Portal 中复制 Provider。

跨服务调用方依赖 `integration-api` 中的
`com.rigour.integration.api.v1.DhbIntegrationApi`、`DhbProductApi`、`DhbOrderApi` 和
`com.rigour.integration.api.v1.model.DhbApiModels`。该 API 模块只包含本平台契约，
不包含账号、密码、Token、Secret Resolver 或第三方 HTTP 实现。

ERP、CRM、Order 在调用订货宝数据接口前，通过 `integration-client` 获取
`tenantId + connectorId` 唯一租约。租约覆盖一整轮领域同步并由客户端定时续租；释放、续租都必须
精确匹配随机 token，进程异常后由 TTL 回收。并发获取返回稳定 `SYNC_ALREADY_RUNNING`：手工请求
保留 HTTP 409，定时任务只记录跳过，不写失败检查点。领域服务本地对象锁继续保留，负责防止同一
领域对象在本服务内重入。

调用方向为 `ERP/Order Center -> Gateway/Integration -> 订货宝`；调用方只使用 API 模块的 DTO
和 HTTP 路径，不读取 `rigour_integration` 表。Order Center 定时调度器另通过未配置到 Gateway
的内部路径发现 `enabled=1`、`object_type=ORDER` 且连接器为 `ACTIVE` 的目标，再以带目标
`tenantId` 的可信 `SERVICE` 身份调用订单查询契约；Integration 不在此过程中返回 Secret 或
模拟租户操作人，也不复制订单主表。当前发现返回的 `taskId` 主要用于调度识别和本地检查点，
订单查询契约仍按 `connectorId` 和时间窗口调用；后续 ERP 不应再复制一份订货宝拉取任务，而应消费
Integration 的 Raw Landing/Outbox 结果。

## 启动与验证

```bash
SPRING_PROFILES_ACTIVE=dev,local \
./mvnw -f services/rg-scdp-integration/integration-server/pom.xml \
  spring-boot:run
```

健康检查：`http://localhost:26882/actuator/health`。完整数据库、Nacos 和共享 DEV 步骤见 [`INTEGRATION_DATABASE_RUNTIME.md`](../../docs/INTEGRATION_DATABASE_RUNTIME.md)。

如果启动日志提示 `Detected failed migration to version ...`，不要手工删除
`flyway_schema_history`。在同一个 IDEA Run Configuration 中保留
`INTEGRATION_DB_MIGRATOR_PASSWORD`，只临时增加 Program arguments：

```text
--rigour.integration.maintenance=flyway-repair
```

维护模式会先执行 Flyway `repair`，再执行 `migrate`，打印迁移状态后直接退出。执行成功后移除该参数，
再正常启动 Integration 服务。

当前已实现客户端适配器、连接测试控制面和手动订单 Worker。Worker 使用连接器配置的
完整 API URL，读取 `env://` Secret 引用，按供应商更新时间窗口分页拉取订单，先写 Raw Landing，
再写订单镜像和 Outbox；重复 payload 幂等跳过，成功后推进 checkpoint。

本机不在 `application-local.yml` 声明凭据；真实值只通过 IDEA Run Configuration 或进程环境注入：

```text
RIGOUR_DHB_DEV_SERIAL_NUMBER=<订货宝接口账号>
RIGOUR_DHB_DEV_PASSWORD=<订货宝接口密码>
```

手动执行入口：

```text
POST /api/v1/integration/dhb/orders/sync-tasks/{taskId}/run
Body: {"from":"2026-08-04T00:00:00Z","to":"2026-08-04T01:00:00Z","pageSize":100}
```

统一定时同步从指定日期开始拉取时，在 Integration 运行配置或 Nacos 中配置：

```text
RIGOUR_DHB_SYNC_ORCHESTRATION_ENABLED=true
RIGOUR_DHB_SYNC_ORCHESTRATION_SCHEDULED_WINDOW_FROM=2026-09-01
```

`scheduled-window-from` 支持 `yyyy-MM-dd`，例如 `2026-09-01` 会按系统时区当天 00:00:00
作为统一同步起点；开启定时同步后每次都按该起点拉取之后的数据。
`enabled=false` 时只关闭定时触发，不影响 Portal 的手动统一同步入口。

飞书导入统一走批次入口：

```text
GET /api/v1/integration/feishu/import-bundles
POST /api/v1/integration/feishu/import-bundles/preflight
POST /api/v1/integration/feishu/import-bundles/{batchId}/runs
```

预检上传的原始 xlsx 只进入批次解析和原始行落库，不在 API 或前端返回服务端本地路径。
切换环境时使用业务人员保留的原始导出文件重新预检和执行。

商品落库同步、客户/仓库/员工目录、死信重放和 Outbox 消费仍未完成；不得用测试账号或猜测字段冒充真实联调。

## 高德 Web 服务的调用控制

四类请求共用 [application.yml](integration-server/src/main/resources/application.yml) 定义的策略。下列变量的后缀可取 `AROUND`（周边搜索）、`TEXT`（关键字搜索）、`DETAIL`（ID 详情）、`REVERSE`（逆地理编码）。本地坐标换算不占用这些额度。

| 配置 | 默认值 | 含义 |
|---|---:|---|
| `RIGOUR_AMAP_QPS_<后缀>` | 1 | 每个实例、每类接口每秒对外发送次数。只允许额外一个不同查询等候下个时隙，最长 1 秒 |
| `RIGOUR_AMAP_DAILY_BUDGET_<后缀>` | 0 | 正数时在本实例按北京时间累计当日出站尝试。0 表示没有预设预算，仍按供应商错误码执行限额保护 |
| `RIGOUR_AMAP_PROVIDER_RESULT_CACHE_ENABLED` | false | 仅在适用授权允许时开启。开启后同租户可短时复用地点候选、有效空结果和精确坐标逆查，默认 5 分钟。建档用的 ID 详情每次重新核验 |

搜索与逆查按租户合并同一次尚未完成的查询。无租户时不合并或复用结果。普通失败限同租户、同请求防重 3 秒。应用权限、查重和建店审核由 CRM 逐次处理。高德原始数据的使用范围应遵守[开放平台服务协议](https://lbs.amap.com/pages/terms/)及企业另行取得的授权。

收到 [10003 或 10044 日超限](https://lbs.amap.com/api/webservice/guide/tools/info) 后，当次密钥对应的接口暂停外发。15 分钟后或次日北京时间零点，以较早者为准，仅当有实际请求时放行一次，便于识别额度恢复。高德 10004 暂停 60 秒，QPS 超限及 HTTP 429 暂停 2 秒。搜索及详情仍返回 503 和原因 `AMAP_DAILY_LIMIT` 或 `AMAP_RATE_LIMIT`，逆查沿用 `FAILED` 与同一错误码。不得把故障视为没有该门店。

Micrometer 的 `rigour.amap.requests` 以 `endpoint` 和 `event` 聚合。`sent` 为调用尝试，`joined` 为并发合并，`hit` 和 `failure_hit` 为结果复用及普通失败防重，`upstream_daily` 和 `upstream_rate` 为上游拒绝，`daily_blocked`、`rate_blocked`、`budget_blocked`、`queue_full` 为本地保护，`probe` 为冷却期满后的查询。按事件分别统计，不能全部求和作为请求次数。无需对外开放 Actuator。

计数、冷却及并发控制都在进程内，重启或更换密钥会重置。多实例、其他环境或外部程序共用账号时，按各实例分配上限并预留其他调用量。无法拆分的低额度应由单一出口统一调度。账号剩余额度以高德控制台为准。
