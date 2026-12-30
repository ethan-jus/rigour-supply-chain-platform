package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomCustomer.READ;
import static com.rigour.merchant.api.v1.model.WecomCustomer.TRANSFER;
import static com.rigour.merchant.api.v1.model.WecomTransfer.*;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.merchant.infrastructure.integration.WecomPrivateClient;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomTransferStore;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomTransferStore.*;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 企微离职待分配客户管理与批量分配编排服务（仅授权管理员/角色可执行）。 */
@Service
public class WecomTransferService {
    private static final Logger log = LoggerFactory.getLogger(WecomTransferService.class);
    private static final int WECOM_BATCH_LIMIT = 100;

    private final StorePoolService pools;
    private final JdbcWecomTransferStore store;
    private final WecomPrivateClient gateway;
    private final Clock clock;

    public WecomTransferService(
            StorePoolService pools,
            JdbcWecomTransferStore store,
            WecomPrivateClient gateway,
            Clock clock) {
        this.pools = pools;
        this.store = store;
        this.gateway = gateway;
        this.clock = clock;
    }

    /** 统一校验离职分配强权限（按钮权限 + 公司级全量范围）。 */
    private AuthorizedOperator authorize() {
        CallerIdentity actor = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(actor.principalScope())
                || actor.tenantId() == null
                || actor.userId() == null
                || !AuthorizationContext.hasPermission(READ)
                || !AuthorizationContext.hasPermission(TRANSFER)) {
            throw new AuthorizationDeniedException(TRANSFER);
        }
        var transferScope = pools.scope(TRANSFER);
        var a = transferScope.access();
        boolean nationalAll = !a.personalLimitEnabled()
                && a.grants().stream().anyMatch(g -> g.national() && "ALL".equals(g.ownerScope()));
        if (!actor.tenantId().toString().equals(a.tenantId())
                || !actor.userId().toString().equals(a.userId())
                || !a.permissions().contains(TRANSFER)
                || !a.permissions().contains("crm:store:library-read")
                || !nationalAll) {
            throw new AuthorizationDeniedException(TRANSFER);
        }
        String operatorName = a.employeeName() != null && !a.employeeName().isBlank()
                ? a.employeeName()
                : (a.employeeCode() != null && !a.employeeCode().isBlank() ? a.employeeCode() : "系统管理员");
        return new AuthorizedOperator(a.tenantId(), a.userId(), operatorName);
    }

    private record AuthorizedOperator(String tenantId, String userId, String operatorName) {}

    public UnassignedContext context() {
        var op = authorize();
        var snap = store.directorySnapshot(op.tenantId());
        if (snap == null) {
            return new UnassignedContext(List.of(), List.of());
        }
        var departedOwners = store.listDepartedOwners(op.tenantId(), snap.company());
        return new UnassignedContext(departedOwners, snap.activeTakeovers());
    }

    public TransferBatchView transfer(TransferCommand cmd) {
        var op = authorize();
        if (cmd == null) throw new RequestValidationException("分配参数不能为空");
        String mode = cmd.mode() == null ? "" : cmd.mode().strip();
        if (!Set.of("SELECTED", "BY_DEPARTED").contains(mode)) {
            throw new RequestValidationException("不支持的分配模式：" + mode);
        }
        if (cmd.takeoverUserids() == null || cmd.takeoverUserids().isEmpty()) {
            throw new RequestValidationException("请至少选择一位在岗接替成员");
        }
        var requestedTakeovers = cmd.takeoverUserids().stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> !s.isBlank())
                .distinct()
                .toList();
        if (requestedTakeovers.isEmpty() || requestedTakeovers.size() > 50) {
            throw new RequestValidationException("在岗接替成员数量无效（1~50 人）");
        }
        var snap = store.directorySnapshot(op.tenantId());
        if (snap == null) {
            throw new StateConflictException("企微客户目录尚未同步完成，请稍后重试");
        }
        var activeAccountsByUid = snap.activeTakeovers().stream()
                .collect(Collectors.toMap(TakeoverAccount::userid, Function.identity(), (a, b) -> a));
        var takeoverAccounts = new ArrayList<TakeoverAccount>(requestedTakeovers.size());
        for (String uid : requestedTakeovers) {
            var acc = activeAccountsByUid.get(uid);
            if (acc == null) {
                throw new RequestValidationException("所选接替成员不存在或非在岗状态：" + uid);
            }
            takeoverAccounts.add(acc);
        }

        List<Long> identityIds = null;
        String handoverFilter = null;
        if ("SELECTED".equals(mode)) {
            if (cmd.identityIds() == null || cmd.identityIds().isEmpty() || cmd.identityIds().size() > 1000) {
                throw new RequestValidationException("请选择 1~1000 位待分配客户");
            }
            identityIds = cmd.identityIds().stream()
                    .filter(Objects::nonNull)
                    .map(String::strip)
                    .filter(s -> s.matches("[1-9][0-9]{0,18}"))
                    .map(Long::parseLong)
                    .distinct()
                    .toList();
            if (identityIds.isEmpty()) {
                throw new RequestValidationException("所选客户标识无效");
            }
            if (cmd.handoverUserid() != null && !cmd.handoverUserid().isBlank()) {
                handoverFilter = cmd.handoverUserid().strip();
            }
        } else {
            if (cmd.handoverUserid() == null || cmd.handoverUserid().isBlank()) {
                throw new RequestValidationException("按离职员工分配时必须指定原离职员工");
            }
            handoverFilter = cmd.handoverUserid().strip();
        }

        var rawTargets = store.findTargets(op.tenantId(), snap.company(), identityIds, handoverFilter);
        var eligible = rawTargets.stream()
                .filter(t -> !t.inProgress())
                .filter(t -> !cmd.skipExistingSales() || !t.hasActiveSales())
                .toList();
        if (eligible.isEmpty()) {
            throw new StateConflictException("没有符合条件的可分配客户（可能已有在岗销售跟进或已提交接替中）");
        }

        // 轮询均分：按目标客户顺序均匀分配给选中的在岗接替成员
        record Planned(UnassignedTarget target, TakeoverAccount takeover) {}
        var grouped = new LinkedHashMap<String, List<Planned>>();
        for (int i = 0; i < eligible.size(); i++) {
            var target = eligible.get(i);
            var takeover = takeoverAccounts.get(i % takeoverAccounts.size());
            String pairKey = target.handoverUserid() + "\0" + takeover.userid();
            grouped.computeIfAbsent(pairKey, k -> new ArrayList<>()).add(new Planned(target, takeover));
        }

        long batchId = IdWorker.getId();
        long nowMs = clock.millis();
        var itemInserts = new ArrayList<TransferItemInsert>(eligible.size());
        int accepted = 0;
        int failed = 0;

        for (var group : grouped.values()) {
            String handoverUid = group.getFirst().target().handoverUserid();
            var takeover = group.getFirst().takeover();
            for (int start = 0; start < group.size(); start += WECOM_BATCH_LIMIT) {
                var slice = group.subList(start, Math.min(start + WECOM_BATCH_LIMIT, group.size()));
                var extIds = slice.stream().map(p -> p.target().externalUserid()).toList();
                var resp = gateway.transferCustomer(
                        op.tenantId(), new TransferCustomerRequest(handoverUid, takeover.userid(), extIds));
                var byExt = new HashMap<String, TransferCustomerItem>();
                if (resp.customers() != null) {
                    for (var c : resp.customers()) byExt.put(c.externalUserid(), c);
                }
                for (var planned : slice) {
                    var t = planned.target();
                    var itemResp = byExt.get(t.externalUserid());
                    int errcode;
                    String errmsg;
                    if (resp.errcode() != 0) {
                        errcode = resp.errcode();
                        errmsg = resp.errmsg();
                    } else if (itemResp == null) {
                        errcode = -1;
                        errmsg = "企微未返回该客户的分配结果";
                    } else {
                        errcode = itemResp.errcode();
                        errmsg = itemResp.errmsg();
                    }
                    String status = errcode == 0 ? "SUBMITTED" : "SUBMIT_FAILED";
                    if (errcode == 0) accepted++;
                    else failed++;
                    itemInserts.add(new TransferItemInsert(
                            IdWorker.getId(), batchId, t.identityId(), t.externalUserid(),
                            t.customerName(), t.displayId(), t.handoverUserid(), t.handoverName(),
                            t.handoverDepartmentName(), takeover.employeeId(), takeover.userid(),
                            takeover.employeeName(), takeover.departmentName(),
                            errcode, truncate(errmsg, 250), status, nowMs));
                }
            }
        }

        store.saveBatch(
                batchId, op.tenantId(), mode, handoverFilter, cmd.skipExistingSales(),
                itemInserts.size(), accepted, failed, op.userId(), op.operatorName(), nowMs, itemInserts);

        log.info("wecom-resigned-transfer tenant={} actor={} batchId={} mode={} total={} accepted={} failed={}",
                op.tenantId(), op.userId(), batchId, mode, itemInserts.size(), accepted, failed);
        return store.findBatch(op.tenantId(), batchId);
    }

    public List<TransferBatchView> listBatches(Integer limit) {
        var op = authorize();
        int safeLimit = limit == null ? 20 : Math.min(Math.max(limit, 1), 50);
        return store.listBatches(op.tenantId(), safeLimit);
    }

    public TransferBatchView batchDetail(String batchIdRaw) {
        var op = authorize();
        long batchId = parseId(batchIdRaw);
        var batch = store.findBatch(op.tenantId(), batchId);
        if (batch == null) throw new RequestValidationException("分配批次不存在");
        return batch;
    }

    public TransferBatchView syncBatch(String batchIdRaw) {
        var op = authorize();
        long batchId = parseId(batchIdRaw);
        var rows = store.findSyncableItems(op.tenantId(), batchId);
        if (rows.isEmpty()) {
            var existing = store.findBatch(op.tenantId(), batchId);
            if (existing == null) throw new RequestValidationException("分配批次不存在");
            return existing;
        }
        var byPair = new LinkedHashMap<String, List<SyncRow>>();
        for (var row : rows) {
            byPair.computeIfAbsent(row.handoverUserid() + "\0" + row.takeoverUserid(), k -> new ArrayList<>()).add(row);
        }
        long nowMs = clock.millis();
        Timestamp syncedAt = Timestamp.from(Instant.ofEpochMilli(nowMs));
        var updates = new ArrayList<Object[]>();
        for (var entry : byPair.values()) {
            String handoverUid = entry.getFirst().handoverUserid();
            String takeoverUid = entry.getFirst().takeoverUserid();
            var remoteStatus = new HashMap<String, TransferResultItem>();
            String cursor = null;
            int guard = 0;
            do {
                var resp = gateway.queryTransferResult(
                        op.tenantId(), new TransferResultRequest(handoverUid, takeoverUid, cursor));
                if (resp.errcode() != 0) {
                    log.warn("wecom-transfer-sync failed tenant={} batchId={} errcode={}",
                            op.tenantId(), batchId, resp.errcode());
                    break;
                }
                if (resp.customers() != null) {
                    for (var c : resp.customers()) remoteStatus.put(c.externalUserid(), c);
                }
                cursor = resp.nextCursor();
            } while (cursor != null && !cursor.isBlank() && ++guard < 50);

            for (var row : entry) {
                var r = remoteStatus.get(row.externalUserid());
                if (r == null) continue;
                String mappedStatus = mapWecomStatus(r.status());
                String msg = statusMessage(r.status());
                Timestamp takeoverTs = r.takeoverTime() == null ? null : Timestamp.from(Instant.ofEpochMilli(r.takeoverTime()));
                updates.add(new Object[]{mappedStatus, takeoverTs, msg, syncedAt, op.tenantId(), row.itemId()});
            }
        }
        store.updateItemSyncStatus(op.tenantId(), updates);
        log.info("wecom-transfer-sync tenant={} actor={} batchId={} updated={}",
                op.tenantId(), op.userId(), batchId, updates.size());
        return store.findBatch(op.tenantId(), batchId);
    }

    private static String mapWecomStatus(int status) {
        return switch (status) {
            case 1 -> "COMPLETED";
            case 2 -> "WAITING";
            case 3 -> "REJECTED";
            case 4 -> "LIMIT_EXCEEDED";
            default -> "WAITING";
        };
    }

    private static String statusMessage(int status) {
        return switch (status) {
            case 1 -> "客户已接替完成";
            case 2 -> "等待客户接替（24小时内未拒绝将自动完成）";
            case 3 -> "客户已点击拒绝转接";
            case 4 -> "接替成员的客户数量已达上限";
            default -> null;
        };
    }

    private static long parseId(String raw) {
        if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) {
            throw new RequestValidationException("批次编号无效");
        }
        return Long.parseLong(raw);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
