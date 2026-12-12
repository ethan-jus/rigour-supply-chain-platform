# AGENTS.md — Platform 开发指引

## 工作方式

- 用户 2026-10-23 明确要求：默认直接在本日常项目目录开发；创建或使用其他工作树必须先说明并征得同意。只使用用户现有的主项目 IDEA 运行项，不自行后台启动另一套 JAR 或创建重复运行配置；需要重启本地服务时告知具体服务，由用户操作。
- 围绕用户目标自主完成必要的实现、重构和验证；涉及前后端契约时，可以联动本工作区的相关仓库。
- **Git 分支与提交约定**：每个新任务/新对话先检查 `git status`（保留已有未提交改动），从最新 `origin/dev` 切出独立 `feature/<主题>` 或 `fix/<主题>` 分支（跨仓库联动使用同名分支）。开发中仅在功能分支本地 commit；验收无误并经用户确认后，再拉取最新 `origin/dev` 对齐、合并到 `dev` 并 `push origin dev`，随后清理已合并的本地临时分支。禁止直接向 `dev`/`main` 未经确认推送或 force-push；同一仓库同一时刻避免多对话并行切分支。
- 不把密钥、生产租户值、飞书导出数据或构建产物纳入 Git。

## 现有架构

- `platform/rigour-platform-bom`：内部库版本清单，不携带运行时依赖。
- `platform/rigour-platform-starter`：HTTP 服务最小基线，聚合 core/context/logging/Web/Validation/Actuator/restclient/loadbalancer，并提供出站服务名寻址（Nacos 注册中心解析实例）。
- `platform/rigour-architecture-tests`：reactor 和服务依赖边界门禁。
- `shared/`：横切契约或最小自动配置；领域逻辑与业务数据放在对应服务。
- `services/`：`rg-scdp-gateway/gateway-server` 加 10 个领域服务；每个领域服务是其 Schema 的单一写者。

`audit/idempotency/outbox/cache/file` 是按需引入的可选库。具体持久化和中间件适配归使用它们的领域服务所有。

规则、查询与缓存变更应按正式上线链路拉通领域归属、调用端、版本、库表/索引、写入与失效路径；优先复用现有 `shared-cache`，不为单次操作建立另一套独立规则或局部缓存。区分可缓存的版本内容与必须及时核验的权限、适用范围和业务状态，并验证发布、事务回滚及跨租户隔离。Sales 拜访规则的跨端合同见 [拜访入口与统一规则缓存](../rigour-sales-workbench/docs/app-visit-entry-performance.md)。

## 服务内分层

- `interfaces` 依赖 `application`；
- `application` 依赖 `domain`；
- `infrastructure` 实现出站端口，可依赖 `application/domain`；
- `domain` 不依赖 Spring、数据库或其他服务实现。

## 工程命名

根工程为 `rigour-supply-chain-digital-platform`；服务聚合目录与 artifactId 为 `rg-scdp-<domain>`，子模块为 `<domain>-api`、`<domain>-server`，实际复用调用策略时保留 `<domain>-client`。网关只有 `gateway-server`，不创建空 API。目录必须与 artifactId 一致。启动类使用 `<Domain>Application`，可执行包为 `<domain>-server.jar`，构建、发布包、容器命令保持一致；类改名后清理旧编译产物。Java 包名、运行服务名、Schema 和 HTTP 路径不随工程改名自动变化。协同、城市运营和渠道代理服务代码已移除；协同历史 SQL 保留在 `docs/retired-services/collaboration/`。

## 实现约定

- 跨服务协作优先使用版本化 API、领域事件或本地投影，保持实现模块独立。
- 跨服务调用只使用 Nacos 注册中心的服务名寻址（base-url 默认值形如 `http://rigour-hr-payroll-service`），禁止写死对端 IP/端口；临时直连只能通过环境变量覆盖。出站 RestClient 必须由注入的 `RestClient.Builder` 构建，才能获得服务名解析拦截器；网关路由使用 `lb://<服务名>`。
- 团队动态参数走 Nacos 配置中心：共享 `rigour-common.yml` + 每服务可选 `<spring.application.name>.yml`，DEV 以 `optional:nacos:` 导入，dataId 缺失不得阻断启动；敏感凭据只走环境变量，禁止进 Nacos。本机与共享环境隔离用 `NACOS_NAMESPACE` 切换命名空间（默认共享 DEV 命名空间，个人命名空间如 `ethan-local`）。
- 所有领域数据、事件、缓存键和对象路径从第一天携带 tenantId。
- 幂等、审计和事务按实际行为验证，不能仅凭注解或空切面声明已实现。
- TODO 说明未完成原因和完成条件；注释用于解释必要的职责、边界和设计原因，不要求固定格式或每个 package 都补文档。

### 代码生命周期（断舍离）

- 替代实现验证后清理本次改动涉及的废弃代码和配置，避免扩大到无关清理。
- 按影响范围检查引用和验证；涉及跨仓库接口时再检查相关仓库。
- 有实际使用方的兼容层可以保留，并说明用途。
- 已执行的 Flyway 迁移文件不得删除或改写，只能新增迁移推进数据库演进。
- Platform 新建数据库、表和字符列统一使用 `utf8mb4` / `utf8mb4_general_ci`。新库使用 `db/bootstrap` 中冻结的 B 基线，已有库保留原 V 迁移校验；两类脚本发布后均不得改写。存量排序规则通过评审后的手动维护转换，生产启动仍关闭 Flyway。修改数据库脚本后运行 `python3 scripts/database/prepare-general-ci-baselines.py --check`，流程见 `docs/DATABASE_COLLATION_POLICY.md`。
- DEV/local 按用户 2026-09-16 确认的方式在服务启动时执行 Flyway；北京 DEV 使用各领域的开发库账号，凭据由开发环境注入，Flyway 复用对应的开发数据源。保留历史校验并禁用 clean、自动 baseline 和乱序迁移；不得为绕过缺表或冲突而关闭迁移或执行 repair。此约定仅限 DEV，生产配置与隔离测试分别处理。

共享环境和部署参考 `../共享DEV研发规范_v1.0.md`；本地开发按实际影响选择流程。

## 验证

```bash
./mvnw verify
```

按改动影响选择编译、定向测试或全量验证；文档和低影响修改无需运行全套测试。跨模块、依赖或架构变化使用上述全量验证。报告实际执行结果与未验证部分。

新增或删除构建模块时更新相关 POM 和必要文档，确保预期模块参与构建。
