package com.rigour.tenant.iam.infrastructure.persistence.settings;

import static com.rigour.tenant.iam.infrastructure.persistence.settings.JdbcAppSettingsStore.bin;

import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.tenant.iam.application.port.out.AppRoleStore;
import com.rigour.tenant.iam.application.service.management.ManagementModels.Actor;
import com.rigour.tenant.iam.application.service.settings.AppAccessModels.*;
import com.rigour.tenant.iam.application.model.settings.AppAuthorizationRole;
import com.rigour.tenant.iam.application.service.settings.AppGrantDeniedException;
import com.rigour.tenant.iam.application.service.settings.RoleDataScopes;
import com.rigour.tenant.iam.domain.model.settings.AppMenuTree;
import com.rigour.tenant.iam.domain.model.settings.AppMenuTree.Node;
import com.rigour.tenant.iam.domain.model.settings.AppScopeRules;
import com.rigour.tenant.iam.infrastructure.persistence.UuidBinaryCodec;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 角色及授权写入始终与菜单版本和审计处于同一个应用事务。 */
@Repository
public class JdbcAppRoleStore implements AppRoleStore {
    private final JdbcTemplate jdbc;
    private final JdbcAppSettingsStore settings;
    private final TransactionTemplate tx;
    private final AppReferenceValidator references;
    private final com.rigour.tenant.iam.application.port.out.AppEmployeeClient employees;
    private final VersionedIamReadCache<JdbcAppSettingsStore.AuthorizationKey, List<AppAuthorizationRole>> authorizationCache = new VersionedIamReadCache<>();

    public JdbcAppRoleStore(
            JdbcTemplate jdbc,
            JdbcAppSettingsStore settings,
            PlatformTransactionManager manager,
            AppReferenceValidator references,
            com.rigour.tenant.iam.application.port.out.AppEmployeeClient employees) {
        this.employees = employees;
        this.references = references;
        this.jdbc = jdbc;
        this.settings = settings;
        this.tx = new TransactionTemplate(manager);
    }

    private byte[] tenant(Actor a) {
        return bin(a.tenantId());
    }

    private byte[] app() {
        return bin(settings.applicationId());
    }

    @Override
    public List<Role> roles(Actor a) {
        settings.requirePermission(a, "supply:role:read");
        return all(a);
    }

    @Override
    public List<Role> memberRoleCatalog(Actor a) {
        settings.requireIdentity(a);
        var p = settings.permissions(a);
        if (!p.contains("supply:user:read") && !p.contains("supply:user:assign-role"))
            throw new AccessDeniedException("无权读取用户角色目录");
        return all(a).stream().filter(r -> !r.protectedRole()).toList();
    }

    // 读取完整的角色定义（包括停用角色和暂时关闭的功能），避免停用后转授或移除保护。
    MemberAssignmentPolicy assignmentPolicy(Actor actor) {
        var definitions = new HashMap<UUID, MemberAssignmentPolicy.Definition>();
        jdbc.query("""
                SELECT r.id,r.role_code,r.status,r.protected_role,r.admin_only_assignment,r.data_scope_mode,
                       COALESCE(n.permission_code,res.permission_code) permission_code
                  FROM iam_app_role r
                  LEFT JOIN iam_app_role_grant g ON g.tenant_id=r.tenant_id AND g.application_id=r.application_id AND g.role_id=r.id
                  LEFT JOIN iam_app_menu_node n ON n.tenant_id=g.tenant_id AND n.application_id=g.application_id AND n.id=g.menu_node_id
                  LEFT JOIN iam_resource res ON res.id=n.resource_id AND res.application_id=n.application_id
                 WHERE r.tenant_id=? AND r.application_id=? AND r.deleted_at IS NULL
                """, (org.springframework.jdbc.core.RowCallbackHandler) row -> {
            UUID id = UuidBinaryCodec.decode(row.getBytes("id"));
            var previous = definitions.get(id);
            boolean management = MemberAssignmentPolicy.managementPermission(row.getString("permission_code"));
            if (previous == null || management && !previous.management())
                definitions.put(id, new MemberAssignmentPolicy.Definition(row.getString("role_code"),
                        "ACTIVE".equals(row.getString("status")), row.getBoolean("protected_role"), management,
                        row.getBoolean("admin_only_assignment"), "MANAGED".equals(row.getString("data_scope_mode"))));
        }, tenant(actor), app());
        boolean admin = protectedAdministrator(actor)
                || JdbcAppSettingsStore.managementPermissions(settings.permissions(actor));
        return new MemberAssignmentPolicy(actor.principalId(), admin, definitions);
    }

    public List<Role> all(Actor a) {
        var policy = assignmentPolicy(a);
        return jdbc.query(
                "SELECT * FROM iam_app_role WHERE tenant_id=? AND application_id=? AND deleted_at"
                        + " IS NULL ORDER BY protected_role DESC,role_name,id",
                (r, n) -> {
                    UUID id = UuidBinaryCodec.decode(r.getBytes("id"));
                    if (!policy.definitions().containsKey(id))
                        throw new StateConflictException("角色已变化，请刷新");
                    var scope =
                            new RoleDataScope(
                                    r.getString("data_scope_mode"),
                                    tools.jackson.databind.json.JsonMapper.builder()
                                            .build()
                                            .readValue(
                                                    r.getString("data_scope_departments") == null
                                                            ? "[]"
                                                            : r.getString("data_scope_departments"),
                                                    new tools.jackson.core.type.TypeReference<
                                                            List<String>>() {}));
                    return new Role(
                            id,
                            r.getString("role_code"),
                            r.getString("role_name"),
                            r.getString("description"),
                            r.getString("status"),
                            r.getBoolean("protected_role"),
                            r.getLong("version"),
                            settings.count(
                                    "SELECT COUNT(*) FROM iam_app_member_role WHERE tenant_id=? AND"
                                            + " application_id=? AND role_id=?",
                                    tenant(a),
                                    app(),
                                    bin(id)),
                            grants(a, id),
                            rules(a, id, scope),
                            scope,
                            r.getBoolean("admin_only_assignment"),
                            policy.definitions().get(id).management(),
                            policy.restricted(id));
                },
                tenant(a),
                app());
    }

    public List<AppAuthorizationRole> authorizationRoles(Actor actor) {
        return settings.authorizationDefinition(actor, authorizationCache, () -> loadAuthorizationRoles(actor));
    }

    private List<AppAuthorizationRole> loadAuthorizationRoles(Actor actor) {
        record Definition(UUID id, String code, String status, RoleDataScope scope) {}
        // Collect rows before loading grants; never borrow a second connection inside a RowMapper.
        var definitions = jdbc.query("""
                SELECT mr.role_id,r.role_code,r.status,r.data_scope_mode,r.data_scope_departments
                  FROM iam_app_member_role mr LEFT JOIN iam_app_role r
                    ON r.tenant_id=mr.tenant_id AND r.application_id=mr.application_id
                   AND r.id=mr.role_id AND r.deleted_at IS NULL
                 WHERE mr.tenant_id=? AND mr.application_id=? AND mr.user_id=? ORDER BY mr.role_id
                """, (rs, row) -> {
            if (rs.getString("status") == null) throw new RequestValidationException("角色不存在");
            String departments = rs.getString("data_scope_departments");
            var scope = new RoleDataScope(rs.getString("data_scope_mode"),
                    tools.jackson.databind.json.JsonMapper.builder().build().readValue(
                            departments == null ? "[]" : departments,
                            new tools.jackson.core.type.TypeReference<List<String>>() {}));
            return new Definition(UuidBinaryCodec.decode(rs.getBytes("role_id")), rs.getString("role_code"), rs.getString("status"), scope);
        }, tenant(actor), app(), bin(actor.principalId()));
        var grants = new HashMap<UUID, Set<UUID>>();
        jdbc.query("""
                SELECT g.role_id,g.menu_node_id FROM iam_app_role_grant g JOIN iam_app_member_role mr
                  ON mr.tenant_id=g.tenant_id AND mr.application_id=g.application_id AND mr.role_id=g.role_id
                 WHERE mr.tenant_id=? AND mr.application_id=? AND mr.user_id=?
                """, (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                grants.computeIfAbsent(UuidBinaryCodec.decode(rs.getBytes("role_id")), ignored -> new HashSet<>())
                        .add(UuidBinaryCodec.decode(rs.getBytes("menu_node_id"))),
                tenant(actor), app(), bin(actor.principalId()));
        return definitions.stream().map(role -> new AppAuthorizationRole(role.id(), role.code(), role.status(),
                grants.getOrDefault(role.id(), Set.of()), role.scope())).toList();
    }

    public Role role(Actor a, UUID id) {
        return all(a).stream()
                .filter(r -> r.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new RequestValidationException("角色不存在"));
    }

    private Set<UUID> grants(Actor a, UUID id) {
        return new HashSet<>(
                jdbc.query(
                        "SELECT menu_node_id FROM iam_app_role_grant WHERE tenant_id=? AND"
                                + " application_id=? AND role_id=?",
                        (r, n) -> UuidBinaryCodec.decode(r.getBytes(1)),
                        tenant(a),
                        app(),
                        bin(id)));
    }

    private List<ScopeRule> rules(Actor a, UUID role, RoleDataScope scope) {
        if (scope.mode() == null) return List.of();
        var grants = grants(a, role);
        return settings.grantedPermissions(a, grants).stream()
                .sorted()
                .map(action -> RoleDataScopes.rule(scope, action))
                .filter(Objects::nonNull)
                .toList();
    }

    @Override
    public List<Node> grantableMenus(Actor a) {
        settings.requirePermission(a, "supply:role:grant");
        return settings.rows(a);
    }

    @Override
    public Role saveRole(Actor a, UUID id, RoleCommand command) {
        if (command == null) throw new RequestValidationException("角色参数不能为空");
        return tx.execute(
                status -> {
                    settings.lock(a);
                    RoleCommand c = unifiedCommand(a, command);
                    settings.requirePermission(
                            a, id == null ? "supply:role:create" : "supply:role:update");
                    Role old = id == null ? null : role(a, id);
                    if (old != null && old.protectedRole())
                        throw new RequestValidationException("受保护的恢复角色不支持普通编辑");
                    if (old != null && old.dataScope() != null && c.dataScope() == null)
                        throw new RequestValidationException("角色已使用统一数据范围，请刷新页面后重试");
                    if (c.version() != (old == null ? 0 : old.version()))
                        throw new StateConflictException("角色已修改，请刷新");
                    String code = text(c.code(), 64, "角色编码").toUpperCase(java.util.Locale.ROOT),
                            name = text(c.name(), 128, "角色名称");
                    if (!code.matches("[A-Z][A-Z0-9_]{1,63}"))
                        throw new RequestValidationException("角色编码使用大写字母、数字和下划线，且以字母开头");
                    if (old != null && !old.code().equals(code))
                        throw new RequestValidationException("角色编码不能修改");
                    if (!Set.of("ACTIVE", "DISABLED").contains(c.status()))
                        throw new RequestValidationException("角色状态无效");
                    if (c.description() != null && c.description().length() > 500)
                        throw new RequestValidationException("角色说明过长");
                    if (c.menuNodeIds() == null || c.rules() == null)
                        throw new RequestValidationException("请提交完整菜单授权和数据规则");
                    boolean adminOnly = c.adminOnlyAssignment() == null
                            ? old != null && old.adminOnlyAssignment() : c.adminOnlyAssignment();
                    boolean protectionChanged = adminOnly != (old != null && old.adminOnlyAssignment());
                    boolean management = settings.rows(a).stream().anyMatch(n -> c.menuNodeIds().contains(n.id())
                            && MemberAssignmentPolicy.managementPermission(n.permissionCode()));
                    if ((protectionChanged || management || (old != null && (old.managementRole() || old.adminOnlyAssignment())))
                            && !assignmentPolicy(a).administrator())
                        throw AppGrantDeniedException.assignment("仅管理员可维护受限角色");
                    if (protectionChanged) settings.requirePermission(a, "supply:role:grant");
                    boolean scopeChanged =
                            !Objects.equals(old == null ? null : old.dataScope(), c.dataScope());
                    boolean grantsChanged =
                            scopeChanged
                                    || (old == null
                                            ? !c.menuNodeIds().isEmpty() || !c.rules().isEmpty()
                                            : !old.menuNodeIds().equals(c.menuNodeIds())
                                                    || !old.rules().equals(c.rules()));
                    if (old != null && (grantsChanged || !old.status().equals(c.status()))
                            && settings.count("SELECT COUNT(*) FROM iam_app_member_role WHERE tenant_id=? AND application_id=? AND user_id=? AND role_id=?",
                                    tenant(a), app(), bin(a.principalId()), bin(id)) > 0)
                        throw AppGrantDeniedException.assignment("不能修改本人已持有角色的权限或状态，请由其他管理员操作");
                    if (grantsChanged) {
                        settings.requirePermission(a, "supply:role:grant");
                        requireDelegable(a, c.menuNodeIds(), c.rules());
                    }
                    if (old != null
                            && (grantsChanged
                                    || (!"ACTIVE".equals(old.status())
                                            && "ACTIVE".equals(c.status())))) {
                        requireDelegable(a, c.menuNodeIds(), c.rules());
                        if (!protectedAdministrator(a)
                                && c.rules().stream()
                                        .anyMatch(r -> Set.of("CURRENT", "MANAGED").contains(r.departmentMode())))
                            for (String employeeCode :
                                    jdbc.queryForList(
                                            "SELECT b.employee_code FROM iam_app_member_role mr"
                                                + " JOIN iam_app_employee_binding b ON"
                                                + " b.tenant_id=mr.tenant_id AND"
                                                + " b.application_id=mr.application_id AND"
                                                + " b.user_id=mr.user_id WHERE mr.tenant_id=? AND"
                                                + " mr.application_id=? AND mr.role_id=?",
                                            String.class,
                                            tenant(a),
                                            app(),
                                            bin(id)))
                                requireCurrentDepartmentDelegable(
                                        a,
                                        employees.employee(a.tenantId(), employeeCode),
                                        c.rules());
                    }
                    Map<UUID, Node> nodes =
                            settings.rows(a).stream()
                                    .collect(Collectors.toMap(Node::id, Function.identity()));
                    for (UUID node : c.menuNodeIds())
                        if (!nodes.containsKey(node)
                                || !AppMenuTree.enabled(nodes.get(node), nodes))
                            throw new RequestValidationException("授权菜单不存在或已停用");
                    Set<String> actions =
                            settings.grantedPermissions(a, c.menuNodeIds());
                    Set<String> ruleActions = new HashSet<>();
                    for (ScopeRule rule : c.rules()) {
                        if (!ruleActions.add(rule.actionCode())
                                || !actions.contains(rule.actionCode()))
                            throw new RequestValidationException("规则动作重复或未授予对应功能");
                        AppScopeRules.validate(
                                rule.actionCode(),
                                rule.objectType(),
                                rule.scopeMode(),
                                rule.departmentMode(),
                                rule.regionMode(),
                                rule.warehouseMode());
                        validateReferences(rule);
                        for (var dimension : rule.references().entrySet())
                            references.requireActive(
                                    a.tenantId(), dimension.getKey(), dimension.getValue());
                    }
                    if (old != null
                            && "ACTIVE".equals(old.status())
                            && "DISABLED".equals(c.status())) {
                        RoleImpact impact = roleImpact(a, old);
                        if (!impact.lastRoleUsernames().isEmpty())
                            throw new RequestValidationException(
                                    "不能停用启用用户的最后一个有效角色，请先分配替代角色："
                                            + String.join("、", impact.lastRoleUsernames()));
                        if (!impact.managementEntryUsernames().isEmpty())
                            throw new RequestValidationException("请先完成管理员交接，不能移除最后一个可用管理入口");
                    }
                    UUID target = id == null ? UUID.randomUUID() : id;
                    if (old == null)
                        jdbc.update(
                                "INSERT INTO"
                                    + " iam_app_role(tenant_id,application_id,id,role_code,role_name,description,status)"
                                    + " VALUES(?,?,?,?,?,?,?)",
                                tenant(a),
                                app(),
                                bin(target),
                                code,
                                name,
                                c.description(),
                                c.status());
                    else
                        jdbc.update(
                                "UPDATE iam_app_role SET"
                                    + " role_name=?,description=?,status=?,version=version+1,updated_at=UTC_TIMESTAMP(6)"
                                    + " WHERE tenant_id=? AND application_id=? AND id=?",
                                name,
                                c.description(),
                                c.status(),
                                tenant(a),
                                app(),
                                bin(target));
                    jdbc.update(
                            "DELETE FROM iam_app_role_grant WHERE tenant_id=? AND application_id=?"
                                    + " AND role_id=?",
                            tenant(a),
                            app(),
                            bin(target));
                    for (UUID node : c.menuNodeIds())
                        jdbc.update(
                                "INSERT INTO"
                                    + " iam_app_role_grant(tenant_id,application_id,role_id,menu_node_id)"
                                    + " VALUES(?,?,?,?)",
                                tenant(a),
                                app(),
                                bin(target),
                                bin(node));
                    if (c.dataScope() != null)
                        jdbc.update(
                                "UPDATE iam_app_role SET admin_only_assignment=?,data_scope_mode=?,data_scope_departments=?"
                                    + " WHERE tenant_id=? AND application_id=? AND id=?",
                                adminOnly, c.dataScope().mode(),
                                tools.jackson.databind.json.JsonMapper.builder()
                                        .build()
                                        .writeValueAsString(c.dataScope().departmentIds()),
                                tenant(a),
                                app(),
                                bin(target));
                    if (c.dataScope() != null)
                        jdbc.update(
                                "DELETE FROM iam_app_member_role_scope WHERE tenant_id=? AND"
                                    + " application_id=? AND role_id=?",
                                tenant(a),
                                app(),
                                bin(target));
                    settings.requireManagementEntry(a);
                    settings.bump(a);
                    settings.audit(
                            a,
                            old == null ? "ROLE_CREATE" : "ROLE_UPDATE",
                            target.toString(),
                            name
                                    + "；仅管理员分配 " + (management || adminOnly)
                                    + "；功能 "
                                    + c.menuNodeIds().size()
                                    + " 项；数据规则 "
                                    + c.rules().size()
                                    + " 项"
                                    + (c.dataScope() == null
                                            ? ""
                                            : "；统一范围 "
                                                    + c.dataScope().mode()
                                                    + "；部门 "
                                                    + c.dataScope().departmentIds()));
                    return role(a, target);
                });
    }

    private RoleCommand unifiedCommand(Actor a, RoleCommand c) {
        RoleDataScopes.validate(c.dataScope());
        references.requireActive(a.tenantId(), "DEPARTMENT", c.dataScope().departmentIds());
        if (c.menuNodeIds() == null) throw new RequestValidationException("请提交菜单授权");
        List<ScopeRule> rules =
                settings.grantedPermissions(a, c.menuNodeIds()).stream()
                        .sorted()
                        .map(action -> RoleDataScopes.rule(c.dataScope(), action))
                        .filter(Objects::nonNull)
                        .toList();
        return new RoleCommand(
                c.code(),
                c.name(),
                c.description(),
                c.status(),
                c.version(),
                c.menuNodeIds(),
                rules,
                c.dataScope(), c.adminOnlyAssignment());
    }

    private static boolean grantsAction(Role role, ScopeRule rule, Map<UUID, Node> menus) {
        return role.menuNodeIds().stream()
                .map(menus::get)
                .filter(Objects::nonNull)
                .anyMatch(
                        n ->
                                rule.actionCode().equals(n.permissionCode())
                                        && AppMenuTree.enabled(n, menus));
    }

    private static boolean covers(ScopeRule owned, ScopeRule requested) {
        return sameCondition(owned, requested)
                || (Objects.equals(owned.actionCode(), requested.actionCode())
                        && "ALL".equals(owned.scopeMode())
                        && "ALL".equals(owned.departmentMode())
                        && "ALL".equals(owned.regionMode())
                        && "ALL".equals(owned.warehouseMode()));
    }

    private static void validateReferences(ScopeRule rule) {
        if (rule.references() == null) throw new RequestValidationException("规则引用不能为空");
        for (var refs : rule.references().entrySet()) {
            if (!AppScopeRules.DIMENSIONS.contains(refs.getKey())
                    || refs.getValue() == null
                    || refs.getValue().size() > 1000
                    || refs.getValue().size() != new HashSet<>(refs.getValue()).size())
                throw new RequestValidationException("规则引用维度或数量无效");
            for (String ref : refs.getValue()) text(ref, 128, "授权范围标识");
        }
        for (String dimension : AppScopeRules.DIMENSIONS) {
            String mode =
                    switch (dimension) {
                        case "DEPARTMENT" -> rule.departmentMode();
                        case "REGION" -> rule.regionMode();
                        default -> rule.warehouseMode();
                    };
            boolean specified = "SPECIFIED".equals(mode),
                    has = !rule.references().getOrDefault(dimension, List.of()).isEmpty();
            if (specified != has)
                throw new RequestValidationException(specified ? "指定范围至少选择一项" : "只有指定范围可以保存固定引用");
        }
    }

    public boolean protectedAdministrator(Actor a) {
        return settings.protectedAdministrator(a);
    }

    /** 普通授权管理员只能再授予自身持有的完整条件；不能拼接两个角色的维度扩权。 */
    public void requireDelegable(Actor a, Set<UUID> nodes, List<ScopeRule> rules) {
        if (protectedAdministrator(a)) return;
        Set<String> owned = settings.permissions(a);
        Map<UUID, Node> menus =
                settings.rows(a).stream().collect(Collectors.toMap(Node::id, Function.identity()));
        List<String> missingPermissions = new ArrayList<>();
        for (UUID id : nodes) {
            Node n = menus.get(id);
            if (n == null)
                throw new AccessDeniedException("只能授予管理边界内的功能");
            if (n.permissionCode() != null && !owned.contains(n.permissionCode()))
                missingPermissions.add(n.permissionCode());
        }
        if (!missingPermissions.isEmpty())
            throw AppGrantDeniedException.functions(missingPermissions);
        Set<UUID> roleIds =
                new HashSet<>(
                        jdbc.query(
                                "SELECT role_id FROM iam_app_member_role WHERE tenant_id=? AND"
                                        + " application_id=? AND user_id=?",
                                (r, n) -> UuidBinaryCodec.decode(r.getBytes(1)),
                                tenant(a),
                                app(),
                                bin(a.principalId())));
        List<ScopeRule> ownedRules =
                all(a).stream()
                        .filter(r -> roleIds.contains(r.id()) && "ACTIVE".equals(r.status()))
                        .flatMap(
                                r ->
                                        r.rules().stream()
                                                .filter(rule -> grantsAction(r, rule, menus)))
                        .toList();
        for (ScopeRule r : rules)
            if (ownedRules.stream().noneMatch(o -> covers(o, r)))
                throw AppGrantDeniedException.dataScope();
    }

    public void requireCurrentDepartmentDelegable(
            Actor actor,
            com.rigour.tenant.iam.application.port.out.AppEmployeeClient.Employee target,
            List<ScopeRule> rules) {
        if (protectedAdministrator(actor)
                || rules.stream().noneMatch(r -> Set.of("CURRENT", "MANAGED").contains(r.departmentMode()))) return;
        Set<UUID> assigned =
                new HashSet<>(
                        jdbc.query(
                                "SELECT role_id FROM iam_app_member_role WHERE tenant_id=? AND"
                                    + " application_id=? AND user_id=?",
                                (r, n) -> UuidBinaryCodec.decode(r.getBytes(1)),
                                tenant(actor),
                                app(),
                                bin(actor.principalId())));
        var menus =
                settings.rows(actor).stream()
                        .collect(Collectors.toMap(Node::id, Function.identity()));
        var ownedAll =
                all(actor).stream()
                        .filter(r -> assigned.contains(r.id()) && "ACTIVE".equals(r.status()))
                        .flatMap(
                                r ->
                                        r.rules().stream()
                                                .filter(
                                                        rule ->
                                                                "ALL".equals(rule.scopeMode())
                                                                        && "ALL"
                                                                                .equals(
                                                                                        rule
                                                                                                .departmentMode())
                                                                        && "ALL"
                                                                                .equals(
                                                                                        rule
                                                                                                .regionMode())
                                                                        && "ALL"
                                                                                .equals(
                                                                                        rule
                                                                                                .warehouseMode())
                                                                        && grantsAction(
                                                                                r, rule, menus)))
                        .map(ScopeRule::actionCode)
                        .collect(Collectors.toSet());
        var restricted =
                rules.stream()
                        .filter(
                                rule ->
                                        Set.of("CURRENT", "MANAGED").contains(rule.departmentMode())
                                                && !ownedAll.contains(rule.actionCode()))
                        .toList();
        if (restricted.isEmpty()) return;
        record Binding(String code, long access) {}
        Binding binding =
                jdbc
                        .query(
                                "SELECT employee_code,hr_access_version FROM"
                                        + " iam_app_employee_binding WHERE tenant_id=? AND"
                                        + " application_id=? AND user_id=?",
                                (rs, n) -> new Binding(rs.getString(1), rs.getLong(2)),
                                tenant(actor),
                                app(),
                                bin(actor.principalId()))
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> new AccessDeniedException("操作者员工关联不可用"));
        var employee = employees.employee(actor.tenantId(), binding.code());
        if (employee == null || !employee.usable() || employee.accessVersion() != binding.access())
            throw new AccessDeniedException("操作者员工关联已失效，请重新核验授权");
        if (restricted.stream().anyMatch(rule -> "MANAGED".equals(rule.departmentMode()))) {
            if (target == null || !target.usable() || employee.managedDepartmentIds().isEmpty())
                throw new AccessDeniedException("无法核验负责部门的可授予边界");
            var allowed = com.rigour.tenant.iam.application.port.out.AppReferenceClient.activeDepartmentsUnder(
                    employee.managedDepartmentIds().stream().map(String::valueOf).toList(),
                    references.references(actor.tenantId(), "DEPARTMENT"));
            if (!target.managedDepartmentIds().stream().map(String::valueOf).allMatch(allowed::contains))
                throw new AccessDeniedException("目标员工负责部门超出可授予边界");
        }
        for (var rule : restricted)
            if ("CURRENT".equals(rule.departmentMode()))
                JdbcAppMemberStore.requireCurrentDepartmentWithin(
                        employee, target, rule.includeDescendants());
    }

    private static boolean sameCondition(ScopeRule a, ScopeRule b) {
        return Objects.equals(a.actionCode(), b.actionCode())
                && Objects.equals(a.objectType(), b.objectType())
                && Objects.equals(a.scopeMode(), b.scopeMode())
                && Objects.equals(a.departmentMode(), b.departmentMode())
                && Objects.equals(a.regionMode(), b.regionMode())
                && Objects.equals(a.warehouseMode(), b.warehouseMode())
                && a.includeDescendants() == b.includeDescendants()
                && Objects.equals(a.references(), b.references());
    }

    @Override
    public RoleImpact impact(Actor a, UUID id) {
        settings.requireIdentity(a);
        Set<String> permissions = settings.permissions(a);
        if (!permissions.contains("supply:role:update")
                && !permissions.contains("supply:role:delete"))
            throw new AccessDeniedException("无权预览角色变更影响");
        return roleImpact(a, role(a, id));
    }

    private RoleImpact roleImpact(Actor a, Role role) {
        String members =
                " FROM iam_app_member_role mr JOIN iam_user u ON u.tenant_id=mr.tenant_id AND"
                    + " u.id=mr.user_id JOIN iam_app_member m ON m.tenant_id=mr.tenant_id AND"
                    + " m.application_id=mr.application_id AND m.user_id=mr.user_id WHERE"
                    + " mr.tenant_id=? AND mr.application_id=? AND mr.role_id=? AND m.deleted_at IS"
                    + " NULL";
        List<String> usernames =
                jdbc.query(
                        "SELECT u.username" + members + " ORDER BY u.username LIMIT 100",
                        (rs, n) -> rs.getString(1),
                        tenant(a),
                        app(),
                        bin(role.id()));
        int activeUsers =
                settings.count(
                        "SELECT COUNT(*)" + members + " AND m.status='ACTIVE'",
                        tenant(a),
                        app(),
                        bin(role.id()));
        List<String> lastRoles =
                jdbc.query(
                        "SELECT u.username"
                                + members
                                + " AND m.status='ACTIVE' AND NOT EXISTS(SELECT 1 FROM"
                                + " iam_app_member_role other_mr JOIN iam_app_role other_r ON"
                                + " other_r.tenant_id=other_mr.tenant_id AND"
                                + " other_r.application_id=other_mr.application_id AND"
                                + " other_r.id=other_mr.role_id WHERE"
                                + " other_mr.tenant_id=mr.tenant_id AND"
                                + " other_mr.application_id=mr.application_id AND"
                                + " other_mr.user_id=mr.user_id AND other_r.id<>mr.role_id AND"
                                + " other_r.status='ACTIVE' AND other_r.deleted_at IS NULL) ORDER"
                                + " BY u.username LIMIT 100",
                        (rs, n) -> rs.getString(1),
                        tenant(a),
                        app(),
                        bin(role.id()));
        List<String> managers =
                settings.hasManagementEntryExcludingRole(a, role.id()) ? List.of() : usernames;
        return new RoleImpact(
                role.id(),
                role.version(),
                role.userCount(),
                usernames,
                role.status(),
                activeUsers,
                lastRoles,
                managers,
                !role.protectedRole()
                        && "ACTIVE".equals(role.status())
                        && lastRoles.isEmpty()
                        && managers.isEmpty(),
                !role.protectedRole() && "DISABLED".equals(role.status()) && role.userCount() == 0);
    }

    @Override
    public void deleteRole(Actor a, UUID id, long version, boolean revoke) {
        tx.executeWithoutResult(
                status -> {
                    settings.lock(a);
                    settings.requirePermission(a, "supply:role:delete");
                    Role role = role(a, id);
                    if (role.protectedRole()) throw new RequestValidationException("不能删除受保护的恢复角色");
                    if (assignmentPolicy(a).restricted(id))
                        throw AppGrantDeniedException.assignment("仅管理员可删除受限角色");
                    if (role.version() != version) throw new StateConflictException("角色已修改，请刷新");
                    if (!"DISABLED".equals(role.status()))
                        throw new RequestValidationException("请先禁用角色，再解除用户关联后删除");
                    if (role.userCount() > 0)
                        throw new RequestValidationException("角色仍分配给用户，请先完成交接并解除关联");
                    jdbc.update(
                            "DELETE FROM iam_app_role_grant WHERE tenant_id=? AND application_id=?"
                                    + " AND role_id=?",
                            tenant(a),
                            app(),
                            bin(id));
                    jdbc.update(
                            "DELETE FROM iam_app_member_role WHERE tenant_id=? AND application_id=?"
                                    + " AND role_id=?",
                            tenant(a),
                            app(),
                            bin(id));
                    jdbc.update(
                            "UPDATE iam_app_role SET"
                                + " deleted_at=UTC_TIMESTAMP(6),status='DISABLED',version=version+1"
                                + " WHERE tenant_id=? AND application_id=? AND id=?",
                            tenant(a),
                            app(),
                            bin(id));
                    settings.requireManagementEntry(a);
                    settings.bump(a);
                    settings.audit(
                            a,
                            "ROLE_DELETE",
                            id.toString(),
                            role.name() + "；撤销成员 " + role.userCount() + " 人");
                });
    }

    private static String text(String value, int max, String label) {
        if (value == null || value.isBlank() || value.strip().length() > max)
            throw new RequestValidationException(label + "不能为空且不能超过 " + max + " 字符");
        return value.strip();
    }
}
