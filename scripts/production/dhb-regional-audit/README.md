# 订货宝战区对账

服务消费已结束的 BUSINESS_CHAIN 定时批次，保存该批次的订货宝接口快照。它等到随后启动的经营看板刷新成功，再在同一生产数据库快照内核对订单、历史关联、回款分配和战区。系统按业务批次 ID 保存结果，即使多次轮询也只对同一批次结算一次。停机后无法重建原时点的批次会留下缺口事件。

交易额按有效订单的原业务日期统计。年度和约定起始日可与手工逐单对账直接比较。回款区分订货宝普通确认凭证票面、订单净已收、看板已确认分配和待确认分配。跨期净额无法从原单与凭证唯一定位时，会列出原单和未定金额。金额使用整数分。客户归属地区按订货宝地区 ID 独立核查。交易按冻结部门或成交时唯一的员工任职记录汇总，回款按回款时的员工部门快照汇总。缺少证据保留原部门，在每批结果的 review_orders 和 review_payments 中列出待核单号。部门差异只触发看板刷新，不按客户地区重放订单。

新增异常有单号与原因。应用过的同版自动工作项可以重新进入原同步队列。看板投影不一致可以提请原有 BI 刷新。实际恢复以随后的逐单复核为准。已作废的款、受保护的历史分配、缺少同版工作项或归属有歧义的款保留复核记录。已核定差异按单号、双方金额、业务单和部门 ID 匹配，原始凭证拆分还核对分配明细和日期。

## 运维

安装脚本在生产主机执行。从既有连接器读取来源配置。数据库账户只读取指定租户视图，并调用两个限定租户的补偿过程。安装参数可用 `python3 install.py --help` 查看。集成库过程使用 V38 迁移。初装提供已核对的私有政策文件与缓存，生产配置和原单明细保存在 Git 之外。首次核验后以 `--enable-compensation` 开启补偿。

```sh
systemctl enable --now rigour-dhb-audit.timer
systemctl status rigour-dhb-audit.timer
journalctl -u rigour-dhb-audit.service -n 20
sudo -u rigour-dhb-audit python3 /opt/rigour-dhb-audit/current/worker.py report
sudo -u rigour-dhb-audit python3 /opt/rigour-dhb-audit/current/worker.py events 0
```

`report` 返回最近批次和精确到分的战区汇总。`events N` 返回编号大于 N 的异常、状态变更及恢复记录。消费端在告知人员后记录已读编号。备份私有状态时应使用 SQLite 备份和同目录的 policy.json。需要暂停时停用本服务的 timer，并等待正在执行的 service 完成。业务定时同步及 BI 刷新沿用原有计划。
