# 本地开发环境配置

配置规则核对日期：2026-12-12。日常共享 DEV 基础设施已迁移至**北京开发机 `152.136.112.170`**（原办公室台式机 `192.168.12.7` 已归档，服务器台账详见 `../../02_系统架构/供应链服务器台账与部署方案.md`）。本机只启动需要调试的服务；实际连接目标以环境变量、Nacos 与 YAML 合并后的配置为准。

## 三种配置，直接选择

每个启动模块的 `src/main/resources` 保留公共 `application.yml`，按用途选择一个环境：

| Profile | 配置文件 | 用途 |
|---|---|---|
| `dev` | `application-dev.yml` | 共享 DEV 配置；默认指向北京开发机容器网络（`scdp-beijing-business-mysql`、`scdp-redis`、`scdp-nacos`）及各领域开发账号，本机直连时可通过环境变量覆盖地址与凭据 |
| `local` | `application-local.yml` | 本机基础设施与个人覆盖（`localhost:3306` / `6379` / `8848`，命名空间 `local`），不要把个人覆盖或密码提交到团队分支 |
| `prod` | `application-prod.yml` | 独立生产配置；生产地址、账号与密钥由生产部署环境注入，关闭 Flyway，不回退到 DEV |

**不再需要同步脚本、外部 properties 文件，也不需要同时选择 `dev,local`。**
公共 `application.yml` 不强制默认环境，避免自动化测试误连共享数据库。

## IDEA怎么启动

1. Reload Maven项目。
2. 选择对应服务的运行配置，Active profiles填 `dev`；普通Application启动项使用参数 `--spring.profiles.active=dev`。
3. 启动前核对运行参数、Nacos 命名空间、服务注册和数据库目标。当前工程为 11 个启动应用，IDEA 历史运行项数量不能用于判断现有服务数量。
4. 个人要改地址或端口时，编辑该服务 `application-local.yml` 的第二段，并改选 `local`。不要把个人覆盖提交到团队分支。

DEV数据库、Redis、Nacos的地址与开发账号直接在DEV YAML，不用每次填写。
COS云密钥、IAM加密密钥和服务间签名密钥仍使用已有IDEA环境变量，已与台式机对齐，不另建配置文件。
新同事只需由负责人一次性提供相应密钥：所有服务使用同一 `RIGOUR_CONTEXT_TRUST_KEY_V1`；IAM另需 `IAM_OIDC_AUTH_ATTRIBUTES_KEY_V1`；所有业务服务共用同一套COS凭据（`RIGOUR_COS_SECRET_ID/KEY`，见 `docs/COS_RECORDING_SETUP.md`）。
IAM沿用既有 `~/.config/rigour/secrets/iam-dev-signing-v1.pem`（权限600）；它是签名私钥，不是新增环境配置，不要自行重新生成。
原有飞书、订货宝的IDEA凭据仍保留。DEV的飞书登录开关与台式机一致默认关闭，需要调试时使用 `RIGOUR_FEISHU_ENABLED=true`。

### 启动时执行数据库迁移

各领域服务在 `application-dev.yml` 中使用各自的领域开发账号（如 `scdp_dev_iam` 等），密码通过环境变量 `${DB_PASSWORD}` 注入，不将密码写入 Git。Flyway 在 `dev`/`local` 下默认复用对应领域数据源并校验、执行增量迁移（具体共享环境容器是否关闭自动迁移以服务器部署配置为准；生产环境固定关闭 Flyway，独立执行迁移）。

当前源码有 Flyway 迁移的 9 个领域服务在开启迁移的 `dev`/`local` 环境下自动执行本服务尚未应用的 SQL（locations 包含 `db/migration` 与 `db/bootstrap`）。Gateway 和 AI 当前无迁移目录；已退出构建的协同服务历史 SQL 不计入启动服务。

迁移失败或历史校验失败时停止启动，不自动 repair。已执行 SQL 不改写；保留 `validate-on-migrate=true`、`baseline-on-migrate=false`、`clean-disabled=true` 和 `out-of-order=false`。新建表/字符列统一 `utf8mb4_general_ci`，修改脚本后运行 `python3 scripts/database/prepare-general-ci-baselines.py --check`。

个人 `local` 覆盖数据源时，迁移自动使用覆盖后的数据库。仅迁移到新版本不代表已初始化供应链租户或切换授权模式。修改配置后需要重新启动对应 IDEA 服务，已运行进程不会自动迁移。

## DEV 基础设施

| 组件 | 北京开发机 `152.136.112.170`（容器网络 / 覆盖变量） |
|---|---|
| MySQL | `scdp-beijing-business-mysql:3306`（可通过 `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` 覆盖），各服务独占自己的 `rigour_*` 库（Sales 为 `rigour_sales`，`local` 默认 `rigour_sales_work`） |
| Redis | `scdp-redis:6379`（可通过 `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` 覆盖） |
| Nacos | `scdp-nacos:8848`（可通过 `NACOS_SERVER_ADDR` / `NACOS_USERNAME` / `NACOS_PASSWORD` 覆盖） |
| 开发门户 | 办公室白名单入口 `http://152.136.112.170:5100` |

北京 DEV 默认 Nacos Namespace 为 `scdp-beijing-dev`（本机 `local` 为 `local`，生产为 `scdp-beijing-prod`），可由 `NACOS_NAMESPACE` 覆盖。
当前 DEV 配置开启 Nacos 配置读取和注册，导入 `optional:nacos:rigour-common.yml` 与 `optional:nacos:${spring.application.name}.yml`。本机 DEV/local 并不天然隔离于共享服务池；个人隔离使用独立命名空间，并确认相应服务可被解析。缺少可选 dataId 不阻断启动。
团队动态参数放 Nacos，敏感凭据按现有环境变量规则管理；具体约定见 [AGENTS.md](../AGENTS.md)。本次仅核对源码和修正文档，没有重启或调整共享实例。

## 本机网络变化后的联调检查

电脑切换网络、重新连接 Wi-Fi 或 DHCP 地址变化后，已经启动的服务可能继续向 Nacos 登记启动时的 IP。进程仍在监听、localhost 健康为 UP，甚至注册实例标记 healthy，也不能证明该实例地址可被调用方访问。

2026-11-16 实例：本机从 `192.168.9.100` 变为 `192.168.9.102`；已重启的 Sales / CRM 使用新地址，IAM 等 7 个旧进程仍被发现为旧地址。旧地址端口不可达，App 原生密码验证和令牌交换之后的 Gateway 公司身份校验失败。该 IP 仅是现场记录，不应硬编码为新的配置值。

联调恢复依次核对：

1. 手机开发入口：ADB reverse 中的 IAM / Gateway 端口正确，手机能够访问对应健康接口。
2. 本机服务：对应进程、端口及健康状态正常。
3. 服务发现：核对实际 namespace、服务实例 IP/端口和调用方可达性。客户端实例快照可辅助诊断；恢复后应确认发现结果已更新，不能只看进程存活。
4. 真实链路：验证登录后受保护的 `/api/v1/me` 及目标业务接口；健康检查不是登录、授权或业务成功的证据。

若确认运行中的本机实例登记旧地址，列出实际受影响的服务，由用户重启已有 IDEA 运行项，按 [AGENTS.md](../AGENTS.md) 执行。不要另起重复服务、手工伪造注册、把对端地址写死，或关闭身份验证。重启后继续检查消费者是否已收到新地址。

稳定开发网络可通过运维配置固定租约减少本机地址变化；正式部署仍使用现有 HTTPS 入口和受管服务网络，App 不依赖 ADB，也不内置开发电脑 LAN IP。此说明没有修改网络或部署配置。

## 门户和业务断点调试

本机门户仍访问本机Gateway和IAM，这与“使用DEV数据库”不冲突：

1. 启动IAM（26881）、Gateway（26880）和Order（26885），都选择 `dev`。
2. 门户项目运行 `pnpm dev`，浏览器访问 [本机门户](http://localhost:5100)。
3. Gateway 默认使用 `lb://<服务名>` 路由，领域服务通过注入的 `RestClient.Builder` 按注册服务名调用。实际请求可能到达同命名空间的其他实例，不能把“页面在本机”当作“全部请求都在本机”。需要断点直连时使用相应环境变量临时覆盖，并核对生效配置。

例如要调试ERP，在IDEA启动本机ERP，再在Gateway运行项设置：

```text
ERP_SERVICE_URL=http://localhost:26884
```

或者把该项写在Gateway的 `application-local.yml` 第二段，Gateway选择 `local`。
ERP需要调用本机Integration时，ERP的 `local` 第二段添加：

```yaml
rigour:
  integration:
    base-url: http://localhost:26882
```

其余未覆盖的服务继续按所在 Nacos 命名空间发现。门户/工作台按各自 Vite 配置访问代理；本机 5200 的工作台按需启动。

## 仅保留必要的共享环境边界

- 本机 DEV/local 启动会使用当前配置的领域开发数据源更新所属数据库。启动前检查新增 SQL 与目标数据库。多人共用库时，不能通过修改已执行 SQL 或跳过校验消除版本冲突。
- Integration图片后台任务、订货宝定时同步和BI定时刷新默认关闭，避免个人启动后重复处理共享数据；手动业务调试仍会真实写入DEV数据库/COS。
- 自动化测试继续用测试夹具/Testcontainers，不使用共享DEV数据。
- 所有数据库密码、Nacos 密码、COS、签名私钥和生产凭据均走环境变量或受限部署文件，不提交 Git。

## 本次验证范围

2026-09-15：14个服务的dev/local/prod配置加载与个人覆盖测试通过；`./mvnw verify`构建成功（1220项测试中195项跳过，本机Docker不可用，数据库容器测试未完整执行）。本机IAM、Gateway、ERP、Integration以dev启动，健康检查均返回UP；IAM Discovery/JWKS返回200。验证进程随后关闭，端口留给IDEA。未执行共享数据库迁移、未部署台式机、未做完整浏览器业务验收。
