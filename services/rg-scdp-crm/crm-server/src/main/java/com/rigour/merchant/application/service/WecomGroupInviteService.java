package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomCustomer.GROUP;
import static com.rigour.merchant.api.v1.model.WecomCustomer.READ;
import static com.rigour.merchant.api.v1.model.WecomGroupInvite.*;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.merchant.infrastructure.integration.WecomPrivateClient;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomGroupInviteStore;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomGroupInviteStore.*;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 企微一键拉群编排服务：
 * 1) 发起人（管理员/授权成员）在后台选择客户 + 对接销售 + 拉群人/协同成员 + 群名；
 * 2) 后端向客户对接销售推送企微应用卡片（textcard），携带专属落地页链接；
 * 3) 对接销售在企微内点击卡片打开落地页，页面获取后端签名并调用 wx.openEnterpriseChat 秒建外部客户群并回写 chatId。
 */
@Service
public class WecomGroupInviteService {
    private static final Logger log = LoggerFactory.getLogger(WecomGroupInviteService.class);
    private static final int MAX_GROUP_TOTAL_MEMBERS = 40;
    private static final int MAX_CUSTOMERS = 35;
    private static final long PUBLIC_TOKEN_TTL_MS = 24L * 3600L * 1000L;
    private static final String PUBLIC_LAUNCH_PERMISSION = "crm:wecom:group-launch-public";
    private static final UUID GATEWAY_PRINCIPAL =
            UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final DateTimeFormatter CARD_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final StorePoolService pools;
    private final JdbcWecomGroupInviteStore store;
    private final WecomPrivateClient gateway;
    private final Clock clock;
    private final String publicOrigin;

    public WecomGroupInviteService(
            StorePoolService pools,
            JdbcWecomGroupInviteStore store,
            WecomPrivateClient gateway,
            Clock clock,
            @Value("${rigour.portal.public-origin:https://scm.wpbsaedu.cn}") String publicOrigin) {
        this.pools = pools;
        this.store = store;
        this.gateway = gateway;
        this.clock = clock;
        this.publicOrigin = publicOrigin.replaceAll("/+$", "");
    }

    private record Operator(
            String tenantId, String userId, String employeeId, String employeeCode, String name, StoreScope scope) {}

    private Operator authorizeManage() {
        CallerIdentity actor = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(actor.principalScope())
                || actor.tenantId() == null
                || actor.userId() == null
                || !AuthorizationContext.hasPermission(READ)
                || !AuthorizationContext.hasPermission(GROUP)) {
            throw new AuthorizationDeniedException(GROUP);
        }
        var scope = pools.scope(GROUP);
        var a = scope.access();
        if (!actor.tenantId().toString().equals(a.tenantId())
                || !actor.userId().toString().equals(a.userId())
                || !a.permissions().contains(GROUP)) {
            throw new AuthorizationDeniedException(GROUP);
        }
        String name = !isBlank(a.employeeName()) ? a.employeeName()
                : (!isBlank(a.employeeCode()) ? a.employeeCode() : "系统管理员");
        return new Operator(a.tenantId(), a.userId(), a.employeeId(), a.employeeCode(), name, scope);
    }

    private static boolean accountPermitted(StoreScope scope, DirectoryMember acc) {
        if (!acc.enabled() || isBlank(acc.userid())) {
            return false;
        }
        var a = scope.access();
        if (!a.personalLimitEnabled()) {
            for (var g : a.grants()) {
                if (!g.national()) continue;
                if ("ALL".equals(g.ownerScope())) return true;
                if ("DEPARTMENT".equals(g.ownerScope())
                        && acc.employeeCode() != null
                        && g.departmentIds().stream()
                                .anyMatch(d -> scope.departmentMembers()
                                        .getOrDefault(d + ":" + g.descendants(), List.of()).contains(acc.employeeCode()))) {
                    return true;
                }
            }
        }
        return acc.employeeId() != null && acc.employeeCode() != null
                && acc.employeeId().equals(a.employeeId()) && acc.employeeCode().equals(a.employeeCode());
    }

    public MemberContext memberContext() {
        var op = authorizeManage();
        var dir = store.directoryInfo(op.tenantId());
        if (dir == null) {
            return new MemberContext(null, List.of());
        }
        var activeMembers = dir.members().stream()
                .filter(m -> m.enabled() && !isBlank(m.userid()))
                .sorted(Comparator.comparing((DirectoryMember m) -> m.departmentName() == null ? "" : m.departmentName())
                        .thenComparing(m -> m.name() == null ? "" : m.name())
                        .thenComparing(m -> m.primary() ? 0 : 1))
                .map(m -> new MemberOption(
                        m.employeeId(), m.userid(), m.name(), m.departmentId(), m.departmentName(), m.primary()))
                .toList();
        MemberOption selfOption = null;
        if (op.employeeId() != null) {
            selfOption = activeMembers.stream()
                    .filter(m -> op.employeeId().equals(m.employeeId()))
                    .findFirst()
                    .orElse(null);
        }
        if (selfOption == null && op.employeeCode() != null) {
            selfOption = dir.members().stream()
                    .filter(m -> m.enabled() && op.employeeCode().equals(m.employeeCode()) && !isBlank(m.userid()))
                    .findFirst()
                    .map(m -> new MemberOption(
                            m.employeeId(), m.userid(), m.name(), m.departmentId(), m.departmentName(), m.primary()))
                    .orElse(null);
        }
        return new MemberContext(selfOption, activeMembers);
    }

    public InviteView createInvite(CreateInviteCommand cmd) {
        var op = authorizeManage();
        if (cmd == null || cmd.identityIds() == null || cmd.identityIds().isEmpty() || cmd.identityIds().size() > MAX_CUSTOMERS) {
            throw new RequestValidationException("请选择 1~" + MAX_CUSTOMERS + " 位企微客户发起拉群");
        }
        var identityIds = cmd.identityIds().stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> s.matches("[1-9][0-9]{0,18}"))
                .map(Long::parseLong)
                .distinct()
                .toList();
        if (identityIds.isEmpty()) {
            throw new RequestValidationException("所选客户标识无效");
        }

        var dir = store.directoryInfo(op.tenantId());
        if (dir == null) {
            throw new StateConflictException("企微客户目录尚未同步完成，请稍后重试");
        }

        var permittedByKey = new LinkedHashMap<String, DirectoryMember>();
        var allActiveByUserid = new LinkedHashMap<String, DirectoryMember>();
        DirectoryMember selfMember = null;
        for (var m : dir.members()) {
            if (m.enabled() && !isBlank(m.userid())) {
                allActiveByUserid.putIfAbsent(m.userid(), m);
                if (selfMember == null && ((op.employeeId() != null && op.employeeId().equals(m.employeeId()))
                        || (op.employeeCode() != null && op.employeeCode().equals(m.employeeCode())))) {
                    selfMember = m;
                }
            }
            if (accountPermitted(op.scope(), m)) {
                permittedByKey.put(m.key(), m);
            }
        }

        var relations = store.findActiveRelations(op.tenantId(), dir.company(), identityIds, permittedByKey.keySet());
        var relationsByOwnerUid = new LinkedHashMap<String, List<CustomerRelationRow>>();
        for (var r : relations) {
            var acc = permittedByKey.get(r.employeeKey());
            if (acc == null) continue;
            relationsByOwnerUid.computeIfAbsent(acc.userid(), k -> new ArrayList<>()).add(r);
        }

        // 确定客户对接人（不限销售：优先使用显式指定，其次自动匹配客户当前对接人，再次回退至发起人）
        String salesUid;
        if (!isBlank(cmd.salesUserid())) {
            salesUid = cmd.salesUserid().strip();
            if (!allActiveByUserid.containsKey(salesUid)) {
                throw new RequestValidationException("所选对接人企微账号无效或已停用");
            }
        } else if (!relationsByOwnerUid.isEmpty()) {
            salesUid = relationsByOwnerUid.entrySet().stream()
                    .max(Comparator.<Map.Entry<String, List<CustomerRelationRow>>>comparingInt(e -> e.getValue().size())
                            .thenComparingLong(e -> e.getValue().getFirst().addedAtMs()))
                    .map(Map.Entry::getKey)
                    .orElseThrow(() -> new StateConflictException("未找到可用的客户对接人"));
        } else if (selfMember != null) {
            salesUid = selfMember.userid();
        } else {
            throw new RequestValidationException("请先选择一位接收企微建群卡片的内部对接人");
        }

        var salesMember = allActiveByUserid.get(salesUid);
        if (salesMember == null) {
            throw new RequestValidationException("客户对接人账号无效或已停用");
        }

        // 汇总要拉入的外部客户：优先用已查到的关系行，其余所选客户直接按 identity 补齐，不做额外阻断
        var uniqueCustomers = new LinkedHashMap<Long, IdentityRow>();
        for (var r : relationsByOwnerUid.getOrDefault(salesUid, List.of())) {
            uniqueCustomers.putIfAbsent(
                    r.identityId(),
                    new IdentityRow(r.identityId(), r.externalUserid(), r.customerName(), r.displayId(), r.avatarUrl()));
        }
        if (uniqueCustomers.size() < identityIds.size()) {
            for (var r : relations) {
                uniqueCustomers.putIfAbsent(
                        r.identityId(),
                        new IdentityRow(r.identityId(), r.externalUserid(), r.customerName(), r.displayId(), r.avatarUrl()));
            }
        }
        if (uniqueCustomers.size() < identityIds.size()) {
            for (var row : store.findIdentitiesByIds(op.tenantId(), dir.company(), identityIds)) {
                uniqueCustomers.putIfAbsent(row.identityId(), row);
            }
        }
        var targetIdentities = List.copyOf(uniqueCustomers.values());
        if (targetIdentities.isEmpty()) {
            throw new RequestValidationException("未找到所选的企微客户记录");
        }

        // 组装内部群成员：客户对接人 + 已关联企微的发起人（管理员未关联企微时可不选）+ 协同成员
        var memberUids = new LinkedHashSet<String>();
        memberUids.add(salesMember.userid());
        if (selfMember != null) {
            memberUids.add(selfMember.userid());
        }
        if (cmd.memberUserids() != null) {
            for (String raw : cmd.memberUserids()) {
                if (isBlank(raw)) continue;
                String uid = raw.strip();
                if (allActiveByUserid.containsKey(uid)) {
                    memberUids.add(uid);
                }
            }
        }

        if (memberUids.size() + targetIdentities.size() > MAX_GROUP_TOTAL_MEMBERS) {
            throw new RequestValidationException(
                    "企业微信一键拉群单次上限为 40 人（当前内部成员 " + memberUids.size() + " 人 + 客户 " + targetIdentities.size() + " 人）");
        }

        var memberNames = memberUids.stream()
                .map(uid -> {
                    var m = allActiveByUserid.get(uid);
                    return m != null && !isBlank(m.name()) ? m.name() : uid;
                })
                .toList();

        var externalUserids = targetIdentities.stream().map(IdentityRow::externalUserid).toList();
        var customerSummaries = targetIdentities.stream()
                .map(r -> new CustomerSummary(
                        Long.toString(r.identityId()), r.customerName(), r.displayId(), r.avatarUrl(),
                        salesMember.employeeId(), salesMember.userid(), salesMember.name(), salesMember.departmentName()))
                .toList();

        String groupName = buildGroupName(cmd.groupName(), customerSummaries);
        byte[] tokenBytes = new byte[32];
        RANDOM.nextBytes(tokenBytes);
        String launchToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        String launchUrl = publicOrigin + "/#/wecom/group-launch/" + launchToken;
        long nowMs = clock.millis();

        String customerDesc = customerSummaries.size() == 1
                ? customerSummaries.getFirst().name()
                : customerSummaries.getFirst().name() + " 等 " + customerSummaries.size() + " 位客户";
        String cardDesc = "<div class=\"gray\">" + CARD_TIME.format(Instant.ofEpochMilli(nowMs)) + "</div>"
                + "<div class=\"normal\">发起人：" + escapeHtml(op.name()) + " · 群内成员：" + escapeHtml(String.join("、", memberNames)) + "</div>"
                + "<div class=\"highlight\">点开即自动拉入 " + escapeHtml(customerDesc) + " 并命名「" + escapeHtml(groupName) + "」（免登录，24小时内有效）</div>";

        var notifyResp = gateway.sendTextCard(op.tenantId(), new TextCardMessageRequest(
                List.of(salesMember.userid()),
                "【一键拉群】" + groupName,
                cardDesc,
                launchUrl,
                "立即建群"));

        String status = notifyResp.errcode() == 0 ? "NOTIFIED" : "NOTIFY_FAILED";
        var record = new InviteRecord(
                IdWorker.getId(),
                op.tenantId(),
                launchToken,
                groupName,
                salesMember.employeeId(),
                salesMember.userid(),
                salesMember.name(),
                salesMember.departmentName(),
                op.userId(),
                op.name(),
                selfMember == null ? null : selfMember.userid(),
                List.copyOf(memberUids),
                memberNames,
                externalUserids,
                customerSummaries,
                customerSummaries.size(),
                status,
                notifyResp.errcode(),
                truncate(notifyResp.errcode() == 0 ? "已推送企微建群卡片给对接销售 " + salesMember.name() : notifyResp.errmsg(), 250),
                null,
                nowMs,
                null);
        store.insertInvite(record);
        log.info("wecom-group-invite tenant={} actor={} inviteId={} sales={} members={} customers={} notifyErr={}",
                op.tenantId(), op.userId(), record.id(), salesMember.userid(), memberUids.size(), customerSummaries.size(), notifyResp.errcode());
        return toView(record);
    }

    public List<InviteView> listInvites(Integer limit) {
        var op = authorizeManage();
        int safeLimit = limit == null ? 20 : Math.min(Math.max(limit, 1), 50);
        return store.listInvites(op.tenantId(), safeLimit).stream().map(this::toView).toList();
    }

    private record LaunchAccess(InviteRecord record, boolean targetSales) {}

    private LaunchAccess authorizeLaunch(String tokenRaw) {
        if (isBlank(tokenRaw) || !tokenRaw.matches("[A-Za-z0-9_-]{16,64}")) {
            throw new RequestValidationException("拉群链接无效或已过期");
        }
        CallerIdentity actor = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(actor.principalScope()) || actor.tenantId() == null || actor.userId() == null) {
            throw new AuthorizationDeniedException(GROUP);
        }
        String tenantId = actor.tenantId().toString();
        var record = store.findByToken(tenantId, tokenRaw.strip());
        if (record == null) {
            throw new RequestValidationException("拉群任务不存在或不属于当前企业");
        }

        String callerEmployeeId = resolveCallerEmployeeId();
        boolean isTargetSales = callerEmployeeId != null && callerEmployeeId.equals(record.salesEmployeeId());
        boolean isCreator = actor.userId().toString().equals(record.creatorUserId());
        boolean hasGroupPerm = AuthorizationContext.hasPermission(GROUP);
        if (!isTargetSales && !isCreator && !hasGroupPerm) {
            throw new AuthorizationDeniedException(GROUP);
        }
        return new LaunchAccess(record, isTargetSales);
    }

    private String resolveCallerEmployeeId() {
        for (String action : List.of(GROUP, READ, "crm:pool:private-read")) {
            if (AuthorizationContext.hasPermission(action)) {
                try {
                    var scope = pools.scope(action);
                    if (scope != null && scope.access() != null && !isBlank(scope.access().employeeId())) {
                        return scope.access().employeeId();
                    }
                } catch (RuntimeException ignored) {
                    // 尝试下一个可用权限域以提取当前登录人 employeeId
                }
            }
        }
        return null;
    }

    public LaunchPayload launchDetail(String token) {
        var access = authorizeLaunch(token);
        return toLaunchPayload(access.record(), access.targetSales());
    }

    public JsSdkConfig launchSignature(String token, SignatureCommand cmd) {
        var access = authorizeLaunch(token);
        if (cmd == null || isBlank(cmd.url())
                || (!cmd.url().startsWith("https://") && !cmd.url().startsWith("http://"))) {
            throw new RequestValidationException("签名页面地址无效");
        }
        var sig = gateway.signJsApi(access.record().tenantId(), new JsApiSignatureRequest(cmd.url().strip()));
        return new JsSdkConfig(
                sig.corpId(), sig.agentId(), sig.timestamp(), sig.nonceStr(), sig.corpSignature(), sig.agentSignature());
    }

    public LaunchPayload completeLaunch(String token, CompleteCommand cmd) {
        var access = authorizeLaunch(token);
        String chatId = cmd == null || isBlank(cmd.chatId()) ? null : truncate(cmd.chatId().strip(), 120);
        store.markCompleted(access.record().tenantId(), access.record().launchToken(), chatId, clock.millis());
        var updated = store.findByToken(access.record().tenantId(), access.record().launchToken());
        log.info("wecom-group-created tenant={} inviteId={} chatIdPresent={}",
                access.record().tenantId(), access.record().id(), chatId != null);
        return toLaunchPayload(updated, access.targetSales());
    }

    private InviteRecord requirePublicLaunchToken(String tokenRaw, boolean allowCompleted) {
        CallerIdentity actor = AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(actor.principalScope())
                || !GATEWAY_PRINCIPAL.equals(actor.principalId())
                || !actor.permissions().contains(PUBLIC_LAUNCH_PERMISSION)) {
            throw new AuthorizationDeniedException(PUBLIC_LAUNCH_PERMISSION);
        }
        if (isBlank(tokenRaw) || !tokenRaw.matches("[A-Za-z0-9_-]{32,64}")) {
            throw new RequestValidationException("拉群链接无效");
        }
        var record = store.findByTokenGlobal(tokenRaw.strip());
        if (record == null) {
            throw new RequestValidationException("建群任务不存在或链接无效");
        }
        if (!"CREATED".equals(record.status()) && clock.millis() - record.createdAtMs() > PUBLIC_TOKEN_TTL_MS) {
            throw new StateConflictException("该建群卡片已超过 24 小时有效期，请管理员重新发起一键拉群");
        }
        if (!allowCompleted && "CREATED".equals(record.status())) {
            throw new StateConflictException("该群聊已完成创建，无需重复建群");
        }
        return record;
    }

    public LaunchPayload publicLaunchDetail(String token) {
        var r = requirePublicLaunchToken(token, true);
        boolean created = "CREATED".equals(r.status());
        return new LaunchPayload(
                Long.toString(r.id()),
                r.groupName(),
                r.salesEmployeeId(),
                r.salesUserid(),
                r.salesName(),
                r.salesDepartmentName(),
                r.creatorName(),
                r.memberUserids(),
                r.memberNames(),
                created ? List.of() : r.externalUserids(),
                r.customers(),
                r.status(),
                r.chatId(),
                r.createdAtMs(),
                r.completedAtMs(),
                true);
    }

    public JsSdkConfig publicLaunchSignature(String token, SignatureCommand cmd) {
        var r = requirePublicLaunchToken(token, false);
        if (cmd == null || isBlank(cmd.url())
                || (!cmd.url().startsWith("https://") && !cmd.url().startsWith("http://"))) {
            throw new RequestValidationException("签名页面地址无效");
        }
        var sig = gateway.signJsApi(r.tenantId(), new JsApiSignatureRequest(cmd.url().strip()));
        return new JsSdkConfig(
                sig.corpId(), sig.agentId(), sig.timestamp(), sig.nonceStr(), sig.corpSignature(), sig.agentSignature());
    }

    public LaunchPayload publicCompleteLaunch(String token, CompleteCommand cmd) {
        var r = requirePublicLaunchToken(token, true);
        String chatId = cmd == null || isBlank(cmd.chatId()) ? null : truncate(cmd.chatId().strip(), 120);
        store.markCompleted(r.tenantId(), r.launchToken(), chatId, clock.millis());
        var updated = store.findByToken(r.tenantId(), r.launchToken());
        log.info("wecom-group-created-public tenant={} inviteId={} chatIdPresent={}",
                r.tenantId(), r.id(), chatId != null);
        return publicLaunchDetail(updated.launchToken());
    }

    private InviteView toView(InviteRecord r) {
        return new InviteView(
                Long.toString(r.id()),
                r.launchToken(),
                publicOrigin + "/#/wecom/group-launch/" + r.launchToken(),
                r.groupName(),
                r.salesEmployeeId(),
                r.salesUserid(),
                r.salesName(),
                r.salesDepartmentName(),
                r.creatorName(),
                r.creatorUserid(),
                r.memberUserids(),
                r.memberNames(),
                r.customers(),
                r.customerCount(),
                r.status(),
                r.notifyErrcode(),
                r.notifyErrmsg(),
                r.chatId(),
                r.createdAtMs(),
                r.completedAtMs());
    }

    private static LaunchPayload toLaunchPayload(InviteRecord r, boolean targetSales) {
        return new LaunchPayload(
                Long.toString(r.id()),
                r.groupName(),
                r.salesEmployeeId(),
                r.salesUserid(),
                r.salesName(),
                r.salesDepartmentName(),
                r.creatorName(),
                r.memberUserids(),
                r.memberNames(),
                r.externalUserids(),
                r.customers(),
                r.status(),
                r.chatId(),
                r.createdAtMs(),
                r.completedAtMs(),
                targetSales);
    }

    private static String buildGroupName(String raw, List<CustomerSummary> customers) {
        if (!isBlank(raw)) return truncate(raw.strip(), 60);
        String first = customers.isEmpty() || isBlank(customers.getFirst().name()) ? "客户" : customers.getFirst().name().strip();
        String base = customers.size() == 1
                ? "瑞盖服务群-" + first
                : "瑞盖服务群-" + first + "等" + customers.size() + "位";
        return truncate(base, 60);
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
