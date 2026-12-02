# Sales Work Service

Sales Work 是飞书销售 H5 和 Portal 销售管理的业务后端，北京 DEV 和生产使用 `rigour_sales`，本地默认使用 `rigour_sales_work`。

## 数据主权

- 主写：销售画像、团队、外勤规则、H5 签到/签退、销售工作日、定位、拜访、录音业务关系、复核和销售日结候选。
- 只读引用/投影：HR 员工任职、CRM 客户门店和销售归属。
- 不主写：CRM 门店、HR 正式考勤、薪酬、COS 二进制对象和 AI 模型结果原文。

## 当前落地

- HR 一期考勤通过 `/api/v1/sales/attendance-evidence` 按员工批量读取已提交、未删除的临时拜访打卡日期，上海日期去重；不套用拜访绩效审核和录音门槛。接口只接受签名服务身份及 `sales:attendance:source-read`，不写 HR 考勤或薪资。

- `sales-api` 保留版本化跨服务契约边界；
- `sales-work-service` 已接入 JDBC、MyBatis-Plus、Flyway、幂等、Outbox 和审计落库；
- Flyway V1 建立规则、销售组织投影、打卡、位置、拜访、录音、AI 结果快照、复核、幂等、Outbox 和审计表；V2 增加 IAM 到 Sales Work 的身份投影；V3 增加拜访结果字段；V4 增加录音片段客户端幂等标识；V5修复启用录音规则的0秒异常；V6增加不保存音频的短录音审计事实；V7固化接触结果；V8补齐现场门头照的相机来源、时间、位置、媒体和幂等事实；V9固化主管计划到真实拜访的一对一执行状态机；V10并发阻止同一销售同日同店的重复活动计划；
- Gateway 已将 `/api/v1/sales/**` 路由到本服务；
- 阶段 1 已实现本人销售上下文、当前外勤规则和 CRM 门店目标的租户/权限隔离查询；
- 已实现签到/重新签到、应用级定位批量上报、中断证据、签退、本人工作日与当日轨迹查询，以及同库事务内的幂等、Outbox 和审计事实；日结只生成 `PENDING_REVIEW` 候选，不写 HR 正式考勤；
- 已实现主管计划、本人负责门店临时拜访、高德 POI 临时拜访三来源；主管计划从管理端下发到销售今日计划，开始拜访后回写进行中、离店后回写完成；所有来源均执行到店/离店位置校验、单一进行中拜访、必填拜访结果、相机门头照和幂等状态流；
- 已实现10分钟自动分片后的幂等录音上传与会话查询；30秒以下音频不入对象存储，只登记幂等短录音审计；飞书 ADTS AAC 由服务端按帧核验时长，不信任客户端自报时长；
- 已实现服务端硬证据自动判定：接触结果、停留、门头照、核验录音和已启用的 AI 规则全部满足时自动确认有效；任何缺口保留异常码进入主管复核，主管查看照片或播放录音均要求敏感权限并写审计；
- IAM V32 为已经具备 H5 拜访写权限的普通销售角色补齐本人轨迹与录音读写权限；部署后需重新进入飞书工作台获取新会话。
- 照片是否真正包含门头仍需图像分析或主管判断；ASR/相关性/重复性 AI、HR/BI 事件消费者和 KPI 仍是独立后续能力。未采用 AI 结果或未支持媒体格式不会被伪装成自动有效，而是进入主管复核。

## 运行边界

开发环境数据源由 Nacos `rigour-sales-work-service.yaml` 与进程 Secret 共同提供。COS 的 `storage-type`、`region`、`bucket`、大小限制、超时和服务端加密开关属于非敏感配置，保存在 application/Nacos；只有 `SecretId`、`SecretKey` 和临时凭据的 `SessionToken` 从部署 Secret 注入。真实密码、COS 凭据和高德 Web Key 不进入 Git、Nacos 或前端。完整配置和腾讯云创建步骤见 [`docs/COS_RECORDING_SETUP.md`](../../docs/COS_RECORDING_SETUP.md)。上下文测试使用轻量测试配置；Sales Work 迁移和纵向闭环使用隔离 MySQL 8.4 Testcontainers 验证，不替代共享 DEV、真实飞书、COS 或跨服务运行时验收。

HR 考勤打卡日期来源由 `MybatisPlusSalesAttendanceSourceStore` / `SalesAttendanceSourceMapper` 查询；只读已提交、未删除打卡并按上海日期去重，与绩效拜访口径独立。
