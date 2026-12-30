package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomBroadcast.*;
import static com.rigour.merchant.api.v1.model.WecomCustomer.BROADCAST;
import static com.rigour.merchant.api.v1.model.WecomCustomer.READ;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import com.rigour.merchant.infrastructure.integration.WecomPrivateClient;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomBroadcastStore;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomBroadcastStore.*;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 企微批量私发消息编排服务（受 crm:wecom-customer:broadcast 独立按钮权限保护）。 */
@Service
public class WecomBroadcastService {
    private static final Logger log = LoggerFactory.getLogger(WecomBroadcastService.class);
    private static final int MAX_CUSTOMERS_PER_BATCH = 10000;

    private final StorePoolService pools;
    private final JdbcWecomBroadcastStore store;
    private final WecomPrivateClient gateway;
    private final CrmEmployeeClient hrClient;
    private final Clock clock;

    @Autowired
    public WecomBroadcastService(
            StorePoolService pools,
            JdbcWecomBroadcastStore store,
            WecomPrivateClient gateway,
            @Autowired(required = false) CrmEmployeeClient hrClient,
            Clock clock) {
        this.pools = pools;
        this.store = store;
        this.gateway = gateway;
        this.hrClient = hrClient;
        this.clock = clock;
    }

    private record Operator(String tenantId, String userId, String operatorName, StoreScope scope) {}

    private Operator authorize() {
        CallerIdentity actor = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(actor.principalScope())
                || actor.tenantId() == null
                || actor.userId() == null
                || !AuthorizationContext.hasPermission(READ)
                || !AuthorizationContext.hasPermission(BROADCAST)) {
            throw new AuthorizationDeniedException(BROADCAST);
        }
        var scope = pools.scope(BROADCAST);
        var a = scope.access();
        if (!actor.tenantId().toString().equals(a.tenantId())
                || !actor.userId().toString().equals(a.userId())
                || !a.permissions().contains(BROADCAST)) {
            throw new AuthorizationDeniedException(BROADCAST);
        }
        boolean hasAnyGrant = a.grants().stream().anyMatch(g ->
                "ALL".equals(g.ownerScope()) || "DEPARTMENT".equals(g.ownerScope()) || "SELF".equals(g.ownerScope()));
        if (!hasAnyGrant) {
            throw new AuthorizationDeniedException(BROADCAST);
        }
        String operatorName = a.employeeName() != null && !a.employeeName().isBlank()
                ? a.employeeName()
                : (a.employeeCode() != null && !a.employeeCode().isBlank() ? a.employeeCode() : "系统管理员");
        return new Operator(a.tenantId(), a.userId(), operatorName, scope);
    }

    private static boolean accountPermitted(StoreScope scope, SalesAccount acc) {
        if (!acc.enabled() || isBlank(acc.userid())) return false;
        var a = scope.access();
        if (!a.personalLimitEnabled()) {
            for (var g : a.grants()) {
                if (!g.national()) continue;
                if ("ALL".equals(g.ownerScope())) return true;
                if ("DEPARTMENT".equals(g.ownerScope())
                        && acc.employeeCode() != null
                        && g.departmentIds().stream()
                                .anyMatch(d -> scope.departmentMembers().getOrDefault(d + ":" + g.descendants(), List.of()).contains(acc.employeeCode()))) {
                    return true;
                }
            }
        }
        return acc.employeeId() != null && acc.employeeCode() != null
                && acc.employeeId().equals(a.employeeId()) && acc.employeeCode().equals(a.employeeCode());
    }

    public UploadImageResult uploadImage(UploadImageCommand cmd) {
        var op = authorize();
        if (cmd == null || isBlank(cmd.base64Content())) {
            throw new RequestValidationException("请先选择要上传的活动图片");
        }
        var resp = gateway.uploadAttachment(
                op.tenantId(), new UploadAttachmentRequest(cmd.filename(), cmd.contentType(), cmd.base64Content()));
        if (resp.errcode() != 0 || isBlank(resp.mediaId())) {
            throw new StateConflictException("企微上传活动图片失败：" + (resp.errmsg() == null ? "未知错误" : resp.errmsg()));
        }
        return new UploadImageResult(resp.mediaId(), isBlank(cmd.filename()) ? "activity.png" : cmd.filename().strip(), resp.createdAt());
    }

    private record ResolvedAudience(
            String company,
            int matchedCustomers,
            int skippedCount,
            Map<String, AccountEntry> accountsByKey,
            Map<String, List<TargetRelation>> groupedByEmployeeKey) {}

    private record AccountEntry(
            String key,
            String employeeId,
            String userid,
            String name,
            String departmentId,
            String departmentName) {}

    private ResolvedAudience resolveAudience(
            Operator op, String modeRaw, List<String> identityIdsRaw, AudienceFilter filter, Boolean deduplicate) {
        String mode = modeRaw == null ? "" : modeRaw.strip();
        if (!Set.of("SELECTED", "FILTERED").contains(mode)) {
            throw new RequestValidationException("不支持的群发圈选模式：" + mode);
        }
        var head = store.directoryHead(op.tenantId());
        if (head == null) {
            throw new StateConflictException("企微客户目录尚未同步完成，请稍后重试");
        }

        // 构建操作者可见的有效企微跟进账号集合（不限销售岗位，包含其他有效企微账号）
        var visibleAccounts = new LinkedHashMap<String, AccountEntry>();
        for (var acc : head.accounts()) {
            if (!accountPermitted(op.scope(), acc)) continue;
            visibleAccounts.put(acc.key(), new AccountEntry(
                    acc.key(), acc.employeeId(), acc.userid(), acc.name(), acc.departmentId(), acc.departmentName()));
        }
        if (visibleAccounts.isEmpty()) {
            return new ResolvedAudience(head.company(), 0, 0, Map.of(), Map.of());
        }

        List<Long> identityIds = null;
        String keyword = null;
        String addedFrom = null;
        String addedTo = null;
        var filteredKeys = new LinkedHashSet<>(visibleAccounts.keySet());

        if ("SELECTED".equals(mode)) {
            if (identityIdsRaw == null || identityIdsRaw.isEmpty() || identityIdsRaw.size() > MAX_CUSTOMERS_PER_BATCH) {
                throw new RequestValidationException("请勾选 1~" + MAX_CUSTOMERS_PER_BATCH + " 位企微客户");
            }
            identityIds = identityIdsRaw.stream()
                    .filter(Objects::nonNull)
                    .map(String::strip)
                    .filter(s -> s.matches("[1-9][0-9]{0,18}"))
                    .map(Long::parseLong)
                    .distinct()
                    .toList();
            if (identityIds.isEmpty()) {
                throw new RequestValidationException("所选客户标识无效");
            }
        } else {
            if (filter != null) {
                if ("MINE".equals(filter.view())) {
                    String selfEmp = op.scope().access().employeeId();
                    filteredKeys.removeIf(k -> !Objects.equals(visibleAccounts.get(k).employeeId(), selfEmp));
                }
                if (!isBlank(filter.departmentId())) {
                    var deptSubtree = departmentSubtree(op.tenantId(), filter.departmentId().strip());
                    filteredKeys.removeIf(k -> {
                        String d = visibleAccounts.get(k).departmentId();
                        return d == null || !deptSubtree.contains(d);
                    });
                }
                if (!isBlank(filter.employeeId())) {
                    String emp = filter.employeeId().strip();
                    filteredKeys.removeIf(k -> !emp.equals(visibleAccounts.get(k).employeeId()));
                }
                if (!isBlank(filter.keyword())) keyword = filter.keyword().strip();
                if (!isBlank(filter.addedFrom())) {
                    validateDate(filter.addedFrom());
                    addedFrom = filter.addedFrom().strip();
                }
                if (!isBlank(filter.addedTo())) {
                    validateDate(filter.addedTo());
                    addedTo = filter.addedTo().strip();
                }
            }
        }

        if (filteredKeys.isEmpty()) {
            return new ResolvedAudience(head.company(), identityIds == null ? 0 : identityIds.size(),
                    identityIds == null ? 0 : identityIds.size(), visibleAccounts, Map.of());
        }

        var rows = store.findSalesTargets(
                op.tenantId(), head.company(), filteredKeys, identityIds, keyword, addedFrom, addedTo, MAX_CUSTOMERS_PER_BATCH + 2000);
        boolean dedupe = !Boolean.FALSE.equals(deduplicate);
        var seenCustomer = new HashSet<Long>();
        var grouped = new LinkedHashMap<String, List<TargetRelation>>();
        int deliverableCount = 0;
        for (var row : rows) {
            if (!visibleAccounts.containsKey(row.employeeKey())) continue;
            if (dedupe && !seenCustomer.add(row.identityId())) continue;
            if (deliverableCount >= MAX_CUSTOMERS_PER_BATCH) break;
            grouped.computeIfAbsent(row.employeeKey(), k -> new ArrayList<>()).add(row);
            deliverableCount++;
        }
        int matched = "SELECTED".equals(mode) ? identityIds.size() : deliverableCount;
        int skipped = Math.max(0, matched - deliverableCount);
        return new ResolvedAudience(head.company(), matched, skipped, visibleAccounts, grouped);
    }

    private Set<String> departmentSubtree(String tenantId, String rootId) {
        var result = new HashSet<String>();
        result.add(rootId);
        if (hrClient == null) return result;
        var depts = hrClient.salesDepartments(tenantId);
        if (depts == null || depts.isEmpty()) return result;
        var children = new HashMap<String, List<String>>();
        for (var d : depts) {
            if (d.parentId() != null) children.computeIfAbsent(d.parentId(), k -> new ArrayList<>()).add(d.id());
        }
        var queue = new ArrayDeque<String>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            for (var child : children.getOrDefault(queue.poll(), List.of())) {
                if (result.add(child)) queue.add(child);
            }
        }
        return result;
    }

    public PreviewResult preview(PreviewCommand cmd) {
        var op = authorize();
        if (cmd == null) throw new RequestValidationException("预览参数不能为空");
        var resolved = resolveAudience(op, cmd.mode(), cmd.identityIds(), cmd.filter(), cmd.deduplicateByCustomer());
        var senders = new ArrayList<SenderSummary>();
        var samples = new ArrayList<CustomerPreview>();
        int deliverable = 0;
        for (var entry : resolved.groupedByEmployeeKey().entrySet()) {
            var acc = resolved.accountsByKey().get(entry.getKey());
            var list = entry.getValue();
            deliverable += list.size();
            senders.add(new SenderSummary(acc.employeeId(), acc.userid(), acc.name(), acc.departmentName(), list.size()));
            for (var r : list) {
                if (samples.size() < 20) {
                    samples.add(new CustomerPreview(
                            Long.toString(r.identityId()), r.customerName(), r.displayId(),
                            r.avatarUrl(), acc.name(), acc.departmentName()));
                }
            }
        }
        senders.sort(Comparator.comparingInt(SenderSummary::customerCount).reversed().thenComparing(SenderSummary::name));
        return new PreviewResult(
                resolved.matchedCustomers(), deliverable, resolved.skippedCount(), senders.size(), senders, samples);
    }

    public BatchView create(CreateCommand cmd) {
        var op = authorize();
        if (cmd == null) throw new RequestValidationException("群发参数不能为空");
        String title = isBlank(cmd.title()) ? "活动消息群发" : truncate(cmd.title().strip(), 120);
        String text = isBlank(cmd.textContent()) ? null : cmd.textContent().strip();
        if (text != null && text.length() > 4000) {
            throw new RequestValidationException("消息正文不能超过 4000 字");
        }
        String imageMediaId = isBlank(cmd.imageMediaId()) ? null : cmd.imageMediaId().strip();
        String imageFilename = isBlank(cmd.imageFilename()) ? null : truncate(cmd.imageFilename().strip(), 120);
        LinkAttachment link = null;
        String linkTitle = isBlank(cmd.linkTitle()) ? null : truncate(cmd.linkTitle().strip(), 120);
        String linkDesc = isBlank(cmd.linkDesc()) ? null : truncate(cmd.linkDesc().strip(), 500);
        String linkUrl = isBlank(cmd.linkUrl()) ? null : cmd.linkUrl().strip();
        String linkPicUrl = isBlank(cmd.linkPicUrl()) ? null : cmd.linkPicUrl().strip();
        if (linkUrl != null || linkTitle != null) {
            if (linkTitle == null || linkUrl == null || (!linkUrl.startsWith("https://") && !linkUrl.startsWith("http://"))) {
                throw new RequestValidationException("活动链接卡片需同时填写标题和以 http(s):// 开头的有效链接");
            }
            link = new LinkAttachment(linkTitle, linkPicUrl, linkDesc, linkUrl);
        }
        if (text == null && imageMediaId == null && link == null) {
            throw new RequestValidationException("请填写活动正文、上传活动海报或配置活动链接卡片");
        }

        var resolved = resolveAudience(op, cmd.mode(), cmd.identityIds(), cmd.filter(), cmd.deduplicateByCustomer());
        if (resolved.groupedByEmployeeKey().isEmpty()) {
            throw new StateConflictException("当前条件下没有可发送的企微客户（所选客户当前无有效的企微跟进人）");
        }

        long batchId = IdWorker.getId();
        long nowMs = clock.millis();
        var taskInserts = new ArrayList<TaskInsert>();
        var recInserts = new ArrayList<RecipientInsert>();
        int totalCustomers = 0;
        int acceptedSenders = 0;
        int failedSenders = 0;

        for (var entry : resolved.groupedByEmployeeKey().entrySet()) {
            var acc = resolved.accountsByKey().get(entry.getKey());
            var customers = entry.getValue();
            totalCustomers += customers.size();
            var extIds = customers.stream().map(TargetRelation::externalUserid).toList();
            var resp = gateway.addGroupMsg(
                    op.tenantId(), new GroupMsgAddRequest(acc.userid(), extIds, text, imageMediaId, link));
            long taskId = IdWorker.getId();
            boolean ok = resp.errcode() == 0 && !isBlank(resp.msgid());
            if (ok) acceptedSenders++;
            else failedSenders++;
            taskInserts.add(new TaskInsert(
                    taskId, batchId, acc.employeeId(), acc.userid(), acc.name(), acc.departmentName(),
                    ok ? resp.msgid() : null, customers.size(), resp.errcode(),
                    truncate(ok ? "已下发至销售企微「群发助手」，待销售一键确认发送" : resp.errmsg(), 250),
                    ok ? "PENDING" : "SUBMIT_FAILED", nowMs));
            var failSet = resp.failList() == null ? Set.<String>of() : new HashSet<>(resp.failList());
            for (var c : customers) {
                String status = !ok || failSet.contains(c.externalUserid()) ? "SUBMIT_FAILED" : "PENDING";
                recInserts.add(new RecipientInsert(
                        IdWorker.getId(), batchId, taskId, c.identityId(), c.externalUserid(),
                        c.customerName(), c.displayId(), acc.userid(), status));
            }
        }

        store.saveBatch(
                batchId, op.tenantId(), title, text, imageMediaId, imageFilename,
                linkTitle, linkDesc, linkUrl, linkPicUrl, cmd.mode().strip(),
                totalCustomers, taskInserts.size(), acceptedSenders, failedSenders,
                op.userId(), op.operatorName(), nowMs, taskInserts, recInserts);

        log.info("wecom-broadcast-create tenant={} actor={} batchId={} senders={} accepted={} customers={}",
                op.tenantId(), op.userId(), batchId, taskInserts.size(), acceptedSenders, totalCustomers);
        return store.findBatch(op.tenantId(), batchId, 0);
    }

    public List<BatchView> listBatches(Integer limit) {
        var op = authorize();
        int safeLimit = limit == null ? 20 : Math.min(Math.max(limit, 1), 50);
        return store.listBatches(op.tenantId(), safeLimit);
    }

    public BatchView batchDetail(String batchIdRaw) {
        var op = authorize();
        long batchId = parseId(batchIdRaw);
        var view = store.findBatch(op.tenantId(), batchId, 0);
        if (view == null) throw new RequestValidationException("群发批次不存在");
        return view;
    }

    public BatchView syncBatch(String batchIdRaw) {
        var op = authorize();
        long batchId = parseId(batchIdRaw);
        var tasks = store.findSyncableTasks(op.tenantId(), batchId);
        if (tasks.isEmpty()) {
            var existing = store.findBatch(op.tenantId(), batchId, 0);
            if (existing == null) throw new RequestValidationException("群发批次不存在");
            return existing;
        }
        var head = store.directoryHead(op.tenantId());
        var employeeKeyByUserid = new HashMap<String, String>();
        if (head != null) {
            for (var acc : head.accounts()) {
                if (isBlank(acc.userid())) continue;
                employeeKeyByUserid.put(acc.userid(), acc.key());
            }
        }

        long nowMs = clock.millis();
        Timestamp syncedTs = Timestamp.from(Instant.ofEpochMilli(nowMs));
        int newlyDetectedDeleted = 0;

        for (var task : tasks) {
            String sendStatus = task.sendStatus();
            Long sentTimeMs = null;
            var taskResp = gateway.getGroupMsgTask(op.tenantId(), new GroupMsgTaskRequest(task.msgid(), null));
            if (taskResp.errcode() == 0 && taskResp.tasks() != null) {
                for (var item : taskResp.tasks()) {
                    if (task.senderUserid().equals(item.userid())) {
                        sendStatus = item.status() == 2 ? "SENT" : "PENDING";
                        sentTimeMs = item.sendTime();
                        break;
                    }
                }
            }

            var recByExt = store.recipientsByExternalId(op.tenantId(), task.taskId());
            var remoteResults = new HashMap<String, GroupMsgSendResultItem>();
            String cursor = null;
            int guard = 0;
            do {
                var sendResp = gateway.getGroupMsgSendResult(
                        op.tenantId(), new GroupMsgSendResultRequest(task.msgid(), task.senderUserid(), cursor));
                if (sendResp.errcode() != 0) break;
                if (sendResp.sendList() != null) {
                    for (var item : sendResp.sendList()) remoteResults.put(item.externalUserid(), item);
                }
                cursor = sendResp.nextCursor();
            } while (!isBlank(cursor) && ++guard < 50);

            int delivered = 0, undelivered = 0, deleted = 0, limited = 0;
            var recUpdates = new ArrayList<Object[]>();
            var deletedIdentityIds = new ArrayList<Long>();
            for (var rec : recByExt.values()) {
                var remote = remoteResults.get(rec.externalUserid());
                String newStatus = rec.deliveryStatus();
                Timestamp sendTs = null;
                if (remote != null) {
                    newStatus = switch (remote.status()) {
                        case 1 -> "DELIVERED";
                        case 2 -> "NOT_FRIEND";
                        case 3 -> "LIMIT_EXCEEDED";
                        default -> "PENDING";
                    };
                    if (remote.sendTime() != null) sendTs = Timestamp.from(Instant.ofEpochMilli(remote.sendTime()));
                    recUpdates.add(new Object[]{newStatus, sendTs, syncedTs, op.tenantId(), rec.id()});
                }
                switch (newStatus) {
                    case "DELIVERED" -> delivered++;
                    case "NOT_FRIEND" -> {
                        deleted++;
                        deletedIdentityIds.add(rec.identityId());
                    }
                    case "LIMIT_EXCEEDED" -> limited++;
                    default -> undelivered++;
                }
            }

            String senderEmpKey = employeeKeyByUserid.getOrDefault(task.senderUserid(), task.senderEmployeeId());
            newlyDetectedDeleted += store.updateTaskSyncResult(
                    op.tenantId(), head == null ? null : head.company(), task.taskId(),
                    sendStatus, sentTimeMs, delivered, undelivered, deleted, limited,
                    nowMs, recUpdates, deletedIdentityIds, senderEmpKey);
        }

        log.info("wecom-broadcast-sync tenant={} actor={} batchId={} newlyDeleted={}",
                op.tenantId(), op.userId(), batchId, newlyDetectedDeleted);
        return store.findBatch(op.tenantId(), batchId, newlyDetectedDeleted);
    }

    public RemindResult remindTask(String batchIdRaw, String taskIdRaw) {
        var op = authorize();
        long batchId = parseId(batchIdRaw);
        long taskId = parseId(taskIdRaw);
        var task = store.findTask(op.tenantId(), batchId, taskId);
        if (task == null) throw new RequestValidationException("群发销售任务不存在");
        if (isBlank(task.msgid())) throw new StateConflictException("该任务尚未提交企微成功，无法催办");
        if ("SENT".equals(task.sendStatus())) throw new StateConflictException("该销售已完成发送，无需催办");
        var resp = gateway.remindGroupMsg(op.tenantId(), new GroupMsgRemindRequest(task.msgid()));
        long nowMs = clock.millis();
        int count = task.remindCount();
        Long lastAt = task.lastRemindedAtMs();
        if (resp.errcode() == 0) {
            store.recordRemind(op.tenantId(), taskId, nowMs);
            count += 1;
            lastAt = nowMs;
        }
        return new RemindResult(Long.toString(taskId), resp.errcode(), resp.errmsg(), count, lastAt);
    }

    private static void validateDate(String raw) {
        try {
            LocalDate.parse(raw.strip());
        } catch (DateTimeParseException ex) {
            throw new RequestValidationException("筛选日期格式无效");
        }
    }

    private static long parseId(String raw) {
        if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) {
            throw new RequestValidationException("编号无效");
        }
        return Long.parseLong(raw);
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
