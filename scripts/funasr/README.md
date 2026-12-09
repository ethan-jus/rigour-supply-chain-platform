# 拜访录音转写与声音登记

Sales 管理拜访录音、声音登记任务和识别结果。FunASR 从私有 HTTP 接口接收音频，在内存和临时目录中处理后返回结果。

## 双进程配置（待发布）

| 用途 | Uvicorn 入口 | Sales 环境变量 | 模型 |
|---|---|---|---|
| 拜访录音转写 | `server:app` | `RIGOUR_SALES_ASR_BASE_URL` | 转写、标点、说话人识别 |
| 声音登记 | `server:enrollment_app` | `RIGOUR_SALES_VOICE_ENROLLMENT_BASE_URL` | 说话人识别 |

拜访转写由 `RIGOUR_SALES_ASR_ENABLED` 开关控制。单独做人声核验可设置 `RIGOUR_SALES_VOICE_ACTIVITY_ENABLED=true`，复用同一私有识别地址和令牌，只返回声学时间区间。该开关未设置时继承转写开关。声音登记可以用 `RIGOUR_SALES_VOICE_ENROLLMENT_ENABLED` 独立开启或关闭，未设置时继承原转写开关。登记关闭时提交会返回服务不可用，手机保留录音。

每个入口启动一个独立进程，分别分配 CPU、内存和并发名额。两个实例可以只读挂载同一份模型文件，并使用现有私有令牌。使用 systemd 时，对应单元是 `rigour-funasr.service` 和 `rigour-voice-enrollment.service`。使用容器时，为登记增加独立的内网服务，Sales 的两个地址应分别指向对应服务。历史单实例配置见下节。

拜访录音沿用原有任务队列。新版 APP 向 Sales 提交带稳定请求标识的登记录音，收到回执后查询登记进度。Sales 在 V49 创建的任务表中暂存录音。服务繁忙或暂时不可用时由后台退避重试。登记成功后更新本人档案，成功、样本不合格或撤销时清除队列中的录音。旧版 APP 的同步接口也使用独立登记进程。

本地并发验收使用合成音频。先用 `scripts/funasr/test_concurrent_inference.py` 验证登记在长录音转写期间完成。需要同时核对业务队列与落库时，运行 Sales 集成测试 `SalesWorkVisitIntegrationTests#enrollmentFinishesDuringRealLongTranscription`。它使用隔离的 MySQL 和本机两个模型进程。设置 `RIGOUR_ASR_QA_AUDIO_DIR` 指向含 240 秒 `visit.m4a` 和有效单人 `enrollment.wav` 的目录，并提供 `RIGOUR_ASR_QA_TRANSCRIPTION_URL`、`RIGOUR_ASR_QA_ENROLLMENT_URL` 和测试用的 `RIGOUR_ASR_QA_TOKEN`。

## 2026-11-17 单实例部署记录

- Ubuntu 22.04 / x86_64，4 vCPU、7.6 GiB RAM、无 GPU。
- `/opt/rigour-funasr`，Python 3.10 虚拟环境，依赖固定于 `requirements.txt`。
- `rigour-funasr.service` 已设开机启动，单 worker、CPUQuota=100%、MemoryHigh=1200M、MemoryMax=1500M。
- 仅监听 `127.0.0.1:18087`，不开放公网识别端口。凭据位于 `/etc/rigour-funasr.env`（root 0600）；不要输出或提交该文件。
- 带字词时间戳的 Paraformer ONNX int8 + CT-Transformer 标点 + Pyannote 3 分段 + 中文 CAM++ 说话人特征，无 PyTorch、无通用大语言模型。模型来源及 SHA256 见 `models-manifest.json`；原先不带时间戳的 ASR 已被替换。

## 历史单实例联调

复用用户已登录的 SSH master：

```sh
ssh -o ControlPath="$HOME/.ssh/rigour-asr-%C" -O forward \
  -L 127.0.0.1:18087:127.0.0.1:18087 ubuntu@82.157.4.176
curl --fail http://127.0.0.1:18087/health
```

端口转发已经建立时不要重复添加。SSH 断开后，本地识别会重试并显示任务状态；恢复通道后继续。正式服务器部署后，Sales 使用受限内网服务地址或同机 loopback，使用环境变量覆盖地址，并保持认证；不依赖开发电脑。

现有 IDEA `SalesApplication` 环境变量增加：

- `RIGOUR_SALES_ASR_ENABLED=true`
- `RIGOUR_SALES_ASR_BASE_URL=http://127.0.0.1:18087`
- `RIGOUR_SALES_ASR_TOKEN`：与服务端相同的私密令牌。

本地 `outputs/funasr-runtime/idea-sales-environment.txt`（忽略提交、0600）保存保留原六项变量后的完整 IDEA 环境变量文本。用户可在本机终端执行下方命令，再粘贴到现有 Sales 运行项的 Environment variables 输入框；不要发到对话中：

```sh
pbcopy < outputs/funasr-runtime/idea-sales-environment.txt
```

按工程 AGENTS.md，由用户在 IDEA 重启 Sales；CRM 展示字段修改也需重启现有 CRM。其他服务不需要重启。

## 流程与约束

1. Sales 校验原录音、保留原始文件。规则开启语音转写时，按 `(tenant_id, clip_id)` 幂等入队。
2. 数据库任务租约防止重复领取。每 5 秒领取一段，HTTP 推理在事务外执行，8 分钟租约、420 秒读取超时。仅处理已结束（CHECKED_OUT）的拜访，按片段顺序处理；同一拜访只能有一个有效租约。
3. FunASR 最多接收 25 MiB、约 10 分钟的一段录音，转换为单声道 16kHz。先合并语音区间，以最多 30 秒核心窗口、两侧各 2 秒上下文转写；按字词时间戳去重，再按语句声学特征对齐说话人，不再按说话人边界切碎文字。满负载返回 429，临时文件自动删除。
4. `sales_recording_analysis` 保存原文、时间段、`asr_model`、请求标识和状态。字词时间来自 ASR 模型，不是人工校正；新增标点必须保持识别文字不变。保存匿名 `speakerId`；无法可靠区分或重叠讲话保留空编号，不虚构身份。
5. 网络或服务繁忙时退避重试，间隔从 30 秒增加到最长 16 分钟。解码失败转 FAILED。过期租约结果不能覆盖新任务。无语音时保存成功的空原文，手机显示“未识别到清晰语音”。
6. 转写成功通过现有版本化 CRM 证据 Outbox 同步技术证据，但不构造 AI 内容结论。既有规则要求内容审核的拜访继续待核验，主管审核路径保留。
7. V39 新增模型字段、将摘要标为未请求，并一次性重发已完成拜访的最新证据；不修改历史 Flyway。
8. `sales_visit_speaker_context` 按 `(tenant_id, visit_id)` 保存匿名特征和版本；每段使用前段上下文，事务同时提交上下文和原文。并发领取、过期回调或事务回滚不能使编号串位。特征不进入手机/管理端接口，不跨拜访使用；未使用另一套前端缓存或识别模型。
9. V40 创建上下文表并将现有已结束录音在原任务行重新排队，补充说话人；不为 App/后台创建副本。A/B/C 是编号展示，具体身份未经确认。
10. 公海/私海展示当前归属下最近已提交拜访，不把待核验当作未拜访，也不增加有效拜访次数；重领后不沿用上一任归属的提交状态。

## 初步实测（仅转写版本，升级前）

使用现有 Redmi DEV 录音，不是人工生成的效果样本：

| 录音长度 | 服务端处理 | 本机到服务器往返 | 说明 |
|---|---:|---:|---|
| 193.60 秒 | 8.248 秒 | 8.349 秒 | 首次请求 |
| 193.60 秒 | 7.962 秒 | 8.095 秒 | 再次请求 |
| 299.776 秒 | 7.247 秒 | 7.316 秒 | 含较多静音 |

加载后常驻约 414 MiB，测试进程峰值 928.7 MiB；测试后 systemd 记账约 624 MiB，共享服务器仍约 1.7 GiB 可用。当前单路可运行，不代表多人并发容量已验收。以后扩容需用真实连续交谈和高峰任务量测试排队耗时。

能辨认部分申请资料、退款等句子；背景声音、远处讲话、人名有明显错字。没有人工逐字参考稿，不报告准确率；不能用此次转写直接自动判定有效拜访。官方前端含 dither，重复识别细节可能略有差异，数据库保留本次实际输出。

基准原文和 SHA256 保存在本机忽略提交的 `outputs/funasr-runtime/benchmarks/`，不放入代码仓库。识别测试脚本 `benchmark.py` 只打印时长和字符数量，原文仅写入指定的 0600 文件。

## 运维检查

```sh
sudo systemctl status rigour-funasr --no-pager
sudo systemctl show rigour-funasr -p MemoryCurrent -p MemoryPeak -p NRestarts
curl --fail http://127.0.0.1:18087/health
sudo journalctl -u rigour-funasr --since '10 minutes ago' --no-pager
```

只停止新识别服务：`sudo systemctl stop rigour-funasr`。不停止既有 Nacos、MySQL、Redis 或销售打卡服务。识别故障不阻塞销售完成拜访，原录音可保留并重试。

完整 DEV 与 Redmi 验收见 [验证记录](../../docs/qa/funasr-20261117.md)。22 段完成录音已真实转写入库，本轮未执行内容分析。


## 说话人区分升级实测

| 现有录音 | 说话人区分加转写 | 测试进程峰值 |
|---|---:|---:|
| 连续片段 0，299.776 秒 | 37.365 秒 | 629.4 MiB |
| 连续片段 1，299.776 秒 | 25.502 秒 | 660.2 MiB |
| 另一拜访，193.6 秒 | 35.494 秒 | 660.2 MiB |

前两段按同次拜访传递上下文，共 4 个编号，第二段复用 B，没有从 A 重排；另一拜访重新从 A 编号，共 3 个。以上是算法输出和耗时证据，不是人工核定人数或准确率。默认分群过碎，经较长独立发言特征聚合后改善；噪声、远处声音、非常短的回答和重叠讲话仍可能错分或不标记。不得据此自动认定真实人名、内容相关性或有效拜访。

实际 HTTP/数据库与真机证据见 [说话人验收](../../docs/qa/speaker-diarization-20261117.md)。


## 2026-11-17 说话人误合并修复

二次聚合已改为 complete linkage，所有成员两两相似度至少0.65才合并，避免不同声音的均值污染销售姓名匹配；姓名识别门槛保持不变。已部署私有识别服务，对用户反馈的一条DEV拜访通过原任务重处理。最新根因、回归、部署与尚存短句误分限制见 [误合并验收记录](../../docs/qa/voice-speaker-merge-fix-20261117.md)。

## 2026-11-17 短句交接与碎片身份优化

当前已部署时间戳 ASR 和标点模型，并用稳定语音证据抑制短噪声新增身份；姓名识别门槛不变，没有固定两人。19 项回归通过；目标录音由原有工作线程重新入库，手机与后台显示一致。低置信度短句保留正文、不强行标人；全文仍有错词，不能报告全句准确。部署、资源、跨段测试及真机结果见 [短句与说话人质量验收](../../docs/qa/voice-speaker-quality-20261117.md)。
