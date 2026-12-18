package com.rigour.order.infrastructure.persistence.repository;

import com.rigour.order.application.service.sales.RegisterPage;
import com.rigour.order.application.service.sales.RegisterDepartments;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.tenant.iam.client.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** 订单数据使用固化归属路径。保留每条角色完整条件，禁止地区与仓库交叉拼接。 */
@Component
public final class OrderDataScope {
    private final SupplyAuthorizationClient client;
    private final JdbcTemplate jdbc;

    private final RegisterDepartments departments;

    public OrderDataScope(SupplyAuthorizationClient client, JdbcTemplate jdbc) {
        this(client, jdbc, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OrderDataScope(SupplyAuthorizationClient client, JdbcTemplate jdbc, RegisterDepartments departments) {
        this.departments = departments;
        this.client = client;
        this.jdbc = jdbc;
    }

    public record Predicate(String sql, List<Object> args) {
        public Predicate {
            args = List.copyOf(args);
        }
    }

    public SupplyAuthorizationView policy(String action) {
        var caller = AuthorizationContext.current().orElse(null);
        if (caller == null || !"TENANT".equals(caller.principalScope())) return null;
        var p =
                SupplyAuthorizationContext.current().isPresent()
                        ? SupplyAuthorizationContext.requireAction(action)
                        : client.authorization(caller, action);
        if ("ACTIVE".equals(p.mode()) && !p.functionAllowed())
            throw new AuthorizationDeniedException(action);
        return "ACTIVE".equals(p.mode()) ? p : null;
    }

    /** 固定 SQL 模板改用 MyBatis 参数映射；业务输入仍只作为绑定值。 */
    public Predicate mapperPredicate(String action, String alias) {
        var p = predicate(action, alias, null);
        var sql = new StringBuilder();
        int i = 0;
        for (char c : p.sql().toCharArray()) {
            if (c == '?') sql.append("#{scope.args[").append(i++).append("]}");
            else sql.append(c);
        }
        return new Predicate(sql.toString(), p.args());
    }

    public Predicate predicate(String action, String alias, Long proposedWarehouse) {
        return predicate(action, alias, proposedWarehouse, null);
    }

    private Predicate predicate(
            String action, String alias, Long proposedWarehouse, String candidateField) {
        return predicate(action, alias, proposedWarehouse, candidateField, true);
    }

    private Predicate predicate(
            String action,
            String alias,
            Long proposedWarehouse,
            String candidateField,
            boolean draftCreator) {
        return predicate(
                policy(action), action, alias, proposedWarehouse, candidateField, draftCreator, alias + "owner_employee_code", null);
    }

    /** 回款读取的 SELF 指向已确认回款人；其余角色条件及范围上限仍由统一策略决定。 */
    public Predicate paymentPredicate(String action, String orderAlias, String paymentAlias) {
        if (!paymentAlias.matches("[a-z_]*[.]?")) throw new IllegalArgumentException("固定别名无效");
        var verified = "CASE WHEN " + paymentAlias + "payment_owner_evidence IS NOT NULL THEN " + paymentAlias;
        return predicate(policy(action), action, orderAlias, null, null, false,
                verified + "payment_owner_code END", verified + "payment_owner_department_id END");
    }

    // 台账的展示、人员选项、列表、统计、导出和详情共用。历史投影只授权读，不参与工资或写操作。
    static String registerDepartment(boolean name) {
        String field = name ? "department_name" : "department_id";
        return "CASE WHEN snap.order_id IS NOT NULL THEN snap." + field
                + " WHEN o.register_department_id IS NOT NULL OR o.register_assignment_id IS NOT NULL"
                + " THEN CASE WHEN BINARY o.register_employee_code=BINARY o.owner_employee_code"
                + " AND o.register_order_date=o.order_date THEN o.register_" + field + " END"
                + " ELSE (SELECT hist." + field + " FROM order_register_history_department hist"
                + " WHERE hist.tenant_id=o.tenant_id COLLATE utf8mb4_general_ci AND hist.order_id=o.id"
                + " AND BINARY hist.employee_code <=> BINARY o.owner_employee_code AND hist.order_date=o.order_date) END";
    }

    // 包含零单据的战区节点，筛选条件仍与台账所在页面的数据范围取交集。
    Set<Long> registerDepartmentIds(RegisterPage page) {
        var scope = policy(page.permission());
        if (scope == null) return Set.of();
        var result = new LinkedHashSet<Long>();
        for (var clause : scope.clauses()) {
            if (!"ORDER".equals(clause.objectType()) || !"DEPARTMENT".equals(clause.scopeMode())
                    || !"SPECIFIED".equals(clause.departments().mode())) continue;
            departmentIds(clause).stream().map(Long::valueOf).forEach(result::add);
        }
        return result;
    }

    private List<String> departmentIds(Clause clause) {
        var ids = clause.departments().references().stream().filter(id -> id.matches("[1-9][0-9]*")).toList();
        return clause.includeDescendants() && departments != null ? departments.expand(ids) : ids;
    }

    /** 调用台账查询时同时使用已冻结快照和已验证的历史任职。 */
    public Predicate registerPredicate(RegisterPage page) {
        return registerPredicate(page, page.permission());
    }

    // 月业绩由订单页发起。回款行按回款人核验同一组页面和导出权限。
    Predicate registerPredicate(RegisterPage page, String permission) {
        var read = registerActionPredicate(page, permission);
        var export = RegisterPage.exportPermission();
        if (export == null) return read;
        var allowed = registerActionPredicate(page, export);
        var args = new ArrayList<>(read.args());
        args.addAll(allowed.args());
        return new Predicate("(" + read.sql() + " AND " + allowed.sql() + ")", args);
    }

    private Predicate registerActionPredicate(RegisterPage page, String action) {
        if (page == RegisterPage.PAYMENTS)
            return paymentPredicate(action, "o.", "p.");
        return predicate(policy(action), action, "o.", null, null, true,
                "COALESCE(snap.employee_code,o.owner_employee_code)",
                registerDepartment(false));
    }

    public void requireRegisterOrder(String tenant,long id,RegisterPage page) {
        if (page==RegisterPage.PAYMENTS) throw new IllegalArgumentException();
        var scope=registerPredicate(page);
        var args=new ArrayList<Object>(List.of(tenant,id));
        args.addAll(scope.args());
        var count=jdbc.queryForObject("SELECT COUNT(*) FROM order_sales_order o LEFT JOIN order_attribution_snapshot snap"
                + " ON snap.tenant_id=o.tenant_id AND snap.order_id=o.id AND snap.state='FROZEN'"
                + " WHERE o.tenant_id=? AND o.id=? AND o.deleted=0 AND " + scope.sql(),Integer.class,args.toArray());
        if (count==null || count!=1) throw new AuthorizationDeniedException(page.permission());
    }

    private Predicate predicate(
            SupplyAuthorizationView p,
            String action,
            String alias,
            Long proposedWarehouse,
            String candidateField,
            boolean draftCreator,
            String selfEmployeeField, String registerDepartment) {
        if (!alias.matches("[a-z_]*[.]?")) throw new IllegalArgumentException("固定别名无效");
        if (p == null) return new Predicate("1=1", List.of());
        List<Object> args = new ArrayList<>();
        List<String> clauses = new ArrayList<>();
        for (var c : p.clauses()) {
            if (!Set.of("ORDER", "FULFILLMENT").contains(c.objectType())
                    || "NONE".equals(c.scopeMode())) continue;
            List<Object> values = new ArrayList<>();
            List<String> and = new ArrayList<>();
            switch (c.scopeMode()) {
                case "SELF" -> {
                    if (p.employeeCode() == null) continue;
                    String self = selfEmployeeField + "=?";
                    values.add(p.employeeCode());
                    if (draftCreator
                            && Set.of("order:read", "order:register-orders:read", "order:register-lines:read", "order:update", "order:cancel", "order:delete")
                                    .contains(action)) {
                        self =
                                "("
                                        + self
                                        + " OR ("
                                        + alias
                                        + "order_status_code='DRAFT' AND "
                                        + alias
                                        + "created_by=?))";
                        values.add(AuthorizationContext.requireCurrent().principalId().toString());
                    }
                    and.add(self);
                }
                case "DEPARTMENT" -> {
                    if ("NONE".equals(c.departments().mode())) continue;
                }
                case "REGION" -> {
                    if ("NONE".equals(c.regions().mode())) continue;
                }
                case "WAREHOUSE" -> {
                    if ("NONE".equals(c.warehouses().mode())) continue;
                }
                case "ALL" -> {}
                default -> {
                    continue;
                }
            }
            if (!"NONE".equals(c.departments().mode())) {
                var limit=c.departments();
                if (registerDepartment == null || !"SPECIFIED".equals(limit.mode())) {
                    and.add(path(limit, c.includeDescendants(), true, alias, values));
                } else {
                    var ids = departmentIds(c);
                    String match=ids.isEmpty() ? "1=0" : registerDepartment + " IN ("
                            + String.join(",",Collections.nCopies(ids.size(),"?")) + ")";
                    values.addAll(ids);
                    if (c.includeDescendants() && draftCreator)
                        match="("+match+" OR (snap.department_id IS NOT NULL AND "+path(limit,true,true,alias,values)+"))";
                    and.add(match);
                }
            }
            if (!"NONE".equals(c.regions().mode()))
                and.add(path(c.regions(), c.includeDescendants(), false, alias, values));
            if (!"NONE".equals(c.warehouses().mode()))
                and.add(
                        warehouse(
                                c.warehouses(), alias, proposedWarehouse, candidateField, values));
            // 本人查询可直接核验订单归属员工；部门/地区范围及写操作仍要求冻结归属。
            boolean ownRead = "SELF".equals(c.scopeMode()) && action.endsWith(":read");
            boolean ownership =
                    (!ownRead && "SELF".equals(c.scopeMode()))
                            || "REGION".equals(c.scopeMode()) || (registerDepartment == null && "DEPARTMENT".equals(c.scopeMode()))
                            || (registerDepartment == null && !Set.of("NONE", "ALL").contains(c.departments().mode()))
                            || !Set.of("NONE", "ALL").contains(c.regions().mode())
                            || ("ORDER".equals(c.objectType())
                                    && !"ALL".equals(p.regionLimit().mode()));
            if (ownership)
                and.add(
                        "("
                                + alias
                                + "order_status_code='DRAFT' OR EXISTS(SELECT 1 FROM"
                                + " order_attribution_snapshot frozen WHERE frozen.tenant_id="
                                + alias
                                + "tenant_id AND frozen.order_id="
                                + alias
                                + "id AND frozen.state='FROZEN'))");
            if (and.isEmpty()) and.add("1=1");
            clauses.add("(" + String.join(" AND ", and) + ")");
            args.addAll(values);
        }
        String role = clauses.isEmpty() ? "1=0" : "(" + String.join(" OR ", clauses) + ")";
        // 履约仍可只按仓库授权；客户地区只在该动作配置了地区条件时适用其上限。
        boolean fulfillment =
                p.clauses().stream().anyMatch(c -> "FULFILLMENT".equals(c.objectType()));
        boolean hasRegion = p.clauses().stream().anyMatch(c -> !"NONE".equals(c.regions().mode()));
        String region =
                (!fulfillment || hasRegion)
                        ? path(p.regionLimit(), true, false, alias, args)
                        : "1=1";
        boolean hasWarehouse =
                proposedWarehouse != null
                        || candidateField != null
                        || fulfillment
                        || p.clauses().stream()
                                .anyMatch(
                                        c ->
                                                !Set.of("NONE", "ALL")
                                                        .contains(c.warehouses().mode()));
        String warehouse =
                hasWarehouse
                        ? warehouse(
                                p.warehouseLimit(), alias, proposedWarehouse, candidateField, args)
                        : "1=1";
        return new Predicate("(" + role + " AND " + region + " AND " + warehouse + ")", args);
    }

    private static String path(
            Limit limit, boolean descendants, boolean department, String alias, List<Object> args) {
        if ("ALL".equals(limit.mode())) return "1=1";
        if (!"SPECIFIED".equals(limit.mode()) || limit.references().isEmpty()) return "1=0";
        List<String> matches = new ArrayList<>();
        for (String ref : limit.references()) {
            if (department && !ref.matches("[1-9][0-9]*")) continue;
            if (descendants)
                matches.add(
                        "JSON_CONTAINS(s."
                                + (department ? "department_path" : "region_path")
                                + ","
                                + (department ? "CAST(? AS JSON)" : "JSON_QUOTE(?)")
                                + ")");
            else matches.add("s." + (department ? "department_id" : "region_code") + "=?");
            args.add(ref);
        }
        if (matches.isEmpty()) return "1=0";
        return "EXISTS(SELECT 1 FROM order_attribution_snapshot s WHERE s.tenant_id="
                + alias
                + "tenant_id AND s.order_id="
                + alias
                + "id AND ("
                + String.join(" OR ", matches)
                + "))";
    }

    private static String warehouse(
            Limit limit, String alias, Long proposed, String candidateField, List<Object> args) {
        if ("ALL".equals(limit.mode())) return "1=1";
        if (!"SPECIFIED".equals(limit.mode()) || limit.references().isEmpty()) return "1=0";
        String field = candidateField == null ? alias + "selected_warehouse_id" : candidateField;
        if (proposed != null) {
            field = "?";
            args.add(proposed);
        }
        args.addAll(limit.references());
        return field
                + " IN ("
                + String.join(",", Collections.nCopies(limit.references().size(), "?"))
                + ")";
    }

    private static final Map<String, String> RELATED =
            Map.of(
                    "order_payment_record",
                    "order_id",
                    "order_refund_record",
                    "order_id",
                    "order_sales_shipment",
                    "sales_order_id",
                    "order_fund_document",
                    "related_order_id");

    public Predicate relatedPredicate(String action, String table) {
        String field = RELATED.get(table);
        if (field == null) throw new IllegalArgumentException("未知关联单据");
        var p = predicate(action, "scoped_order.", null);
        if ("1=1".equals(p.sql())) return p;
        String linked =
                "EXISTS(SELECT 1 FROM order_sales_order scoped_order WHERE scoped_order.tenant_id="
                        + table
                        + ".tenant_id AND scoped_order.id="
                        + table
                        + "."
                        + field
                        + " AND scoped_order.deleted=0 AND "
                        + p.sql()
                        + ")";
        // 非订单资金收付是真实业务类型，只有完整的全量资金授权才能读取没有原单的记录。
        if ("order_fund_document".equals(table) && unrestrictedFinancial(policy(action)))
            linked = "(" + linked + " OR " + table + ".related_order_id IS NULL)";
        if ("order_sales_shipment".equals(table) && unrestrictedFinancial(policy(action)))
            linked = "(" + linked + " OR " + table + ".sales_order_id IS NULL)";
        return new Predicate(linked, p.args());
    }

    public <T> LambdaQueryWrapper<T> applyRelated(
            LambdaQueryWrapper<T> query, String action, String table) {
        var p = relatedPredicate(action, table);
        StringBuilder sql = new StringBuilder();
        int i = 0;
        for (char c : p.sql().toCharArray())
            if (c == '?') sql.append('{').append(i++).append('}');
            else sql.append(c);
        return query.apply(sql.toString(), p.args().toArray());
    }

    public boolean visibleRelated(String tenant, Long id, String action, String table) {
        var p = relatedPredicate(action, table);
        if ("1=1".equals(p.sql())) return true;
        if (id == null) return false;
        List<Object> args = new ArrayList<>(List.of(tenant, id));
        args.addAll(p.args());
        return jdbc.queryForObject(
                        "SELECT COUNT(*) FROM "
                                + table
                                + " WHERE tenant_id=? AND id=? AND deleted=0 AND "
                                + p.sql(),
                        Integer.class,
                        args.toArray())
                == 1;
    }

    public void requireRelated(String tenant, long id, String action, String table) {
        if (!visibleRelated(tenant, id, action, table))
            throw new AuthorizationDeniedException(action);
    }

    private static boolean unrestrictedFinancial(SupplyAuthorizationView p) {
        return p != null
                && "ALL".equals(p.regionLimit().mode())
                && p.clauses().stream()
                        .anyMatch(
                                c ->
                                        "ORDER".equals(c.objectType())
                                                && "ALL".equals(c.scopeMode())
                                                && Set.of("NONE", "ALL")
                                                        .contains(c.departments().mode())
                                                && Set.of("NONE", "ALL")
                                                        .contains(c.regions().mode())
                                                && Set.of("NONE", "ALL")
                                                        .contains(c.warehouses().mode()));
    }

    public void requireRelatedOrder(String tenant, Long order, String action) {
        var p = policy(action);
        if (p == null) return;
        if (order == null) {
            if (action.startsWith("order:fund:") && unrestrictedFinancial(p)) return;
            throw new AuthorizationDeniedException("关联单据缺少当前数据范围可核验的原订单");
        }
        requireOrder(tenant, order, action);
    }

    public void requireStableAssociation(Long before, Long after) {
        if (before != null && !Objects.equals(before, after))
            throw new IllegalArgumentException("已关联原订单的单据不能直接更换原订单");
    }

    public <T> LambdaQueryWrapper<T> apply(LambdaQueryWrapper<T> query, String action) {
        var p = predicate(action, "order_sales_order.", null);
        StringBuilder sql = new StringBuilder();
        int i = 0;
        for (char c : p.sql().toCharArray())
            if (c == '?') sql.append('{').append(i++).append('}');
            else sql.append(c);
        return query.apply(sql.toString(), p.args().toArray());
    }

    public Set<Long> permittedWarehouses(String tenant, long id, List<Long> candidates) {
        if (candidates.isEmpty()) return Set.of();
        if (candidates.size() > 20000) throw new IllegalArgumentException("仓库目录超出查询上限");
        var p = predicate("order:warehouse:select", "o.", null, "candidate.id");
        List<Object> args = new ArrayList<>();
        args.add(
                tools.jackson.databind.json.JsonMapper.builder()
                        .build()
                        .writeValueAsString(candidates));
        args.add(tenant);
        args.add(id);
        args.addAll(p.args());
        return new LinkedHashSet<>(
                jdbc.queryForList(
                        "SELECT candidate.id FROM order_sales_order o JOIN JSON_TABLE(?, '$[*]'"
                                + " COLUMNS(id BIGINT PATH '$')) candidate WHERE o.tenant_id=? AND"
                                + " o.id=? AND o.deleted=0 AND "
                                + p.sql(),
                        Long.class,
                        args.toArray()));
    }

    public void requireAttributedOrder(String tenant, long id, String action) {
        var p = predicate(action, "o.", null, null, false);
        List<Object> args = new ArrayList<>(List.of(tenant, id));
        args.addAll(p.args());
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM order_sales_order o WHERE o.tenant_id=? AND o.id=?"
                                + " AND o.deleted=0 AND "
                                + p.sql(),
                        Integer.class,
                        args.toArray())
                != 1) throw new AuthorizationDeniedException("当前客户归属不在此操作授权范围内");
    }

    public void requireOrder(String tenant, long id, String action) {
        requireOrder(tenant, id, action, null);
    }

    public void requireOrder(String tenant, long id, String action, Long warehouse) {

        var p = predicate(action, "o.", warehouse);
        List<Object> args = new ArrayList<>(List.of(tenant, id));
        args.addAll(p.args());
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM order_sales_order o WHERE o.tenant_id=? AND o.id=?"
                                + " AND o.deleted=0 AND "
                                + p.sql(),
                        Integer.class,
                        args.toArray())
                != 1) throw new AuthorizationDeniedException(action);
    }
}
