package com.rigour.analytics.infrastructure.persistence.scope;

import com.rigour.analytics.application.model.CustomerRegionSelection;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;

import java.util.*;

/** BI 数据过滤器。按菜单动作对应的角色条件过滤并合并多个角色。SQL 片段只由固定字段构造。 */
public final class BiScopePredicates {
    private BiScopePredicates() {}

    public record Sql(String text, List<Object> args) {
        public Sql {
            args = List.copyOf(args);
        }
    }

    public static SupplyAuthorizationView policy() {
        var actor = AuthorizationContext.current().orElse(null);
        if (actor == null || !"TENANT".equals(actor.principalScope())) return null;
        var context =
                SupplyAuthorizationContext.current()
                        .orElseThrow(() -> new AuthorizationDeniedException("bi-supply-context"));
        return context.active()
                ? SupplyAuthorizationContext.requireAction("analytics:dashboard:read")
                : null;
    }

    public static boolean unrestricted(SupplyAuthorizationView p) {
        return "ALL".equals(p.regionLimit().mode())
                && "ALL".equals(p.warehouseLimit().mode())
                && p.clauses().stream()
                        .anyMatch(
                                c ->
                                        "ANALYTICS".equals(c.objectType())
                                                && "ALL".equals(c.scopeMode())
                                                && unlimited(c.departments())
                                                && unlimited(c.regions())
                                                && unlimited(c.warehouses()));
    }

    private static boolean unlimited(Limit l) {
        return Set.of("ALL", "NONE").contains(l.mode());
    }

    public static Sql predicate(SupplyAuthorizationView p, String kind) {
        List<Object> args = new ArrayList<>();
        List<String> or = new ArrayList<>();
        for (var c : p.clauses()) {
            if (!p.functionAllowed()
                    || !"ANALYTICS".equals(c.objectType())
                    || "NONE".equals(c.scopeMode())) continue;
            List<Object> values = new ArrayList<>();
            List<String> and = new ArrayList<>();
            boolean people = Set.of("EMPLOYEE", "VISIT", "CITY").contains(kind);
            boolean settlement = "SETTLEMENT".equals(kind);
            boolean payment = "PAYMENT".equals(kind);
            boolean order = "ORDER".equals(kind) || settlement || payment,
                    inventory = "INVENTORY".equals(kind),
                    customer = "CUSTOMER".equals(kind),
                    object = "OBJECT".equals(kind);
            // 库存汇总没有人员或部门归属，受限角色不能将缺失归属解释为全部数据。
            if (inventory) {
                if (!Set.of("ALL").contains(c.scopeMode())) continue;
                and.add(ids(c.warehouses(), "f.warehouse_id", values));
                or.add("(" + String.join(" AND ", and) + ")");
                args.addAll(values);
                continue;
            }
            if (!order && !inventory && !unlimited(c.warehouses())) continue;
            if ("CITY".equals(kind)
                    && !Set.of("REGION", "DEPARTMENT", "ALL").contains(c.scopeMode())) continue;
            switch (c.scopeMode()) {
                case "SELF" -> {
                    if (p.employeeCode() == null || inventory) continue;
                    and.add((settlement ? "f.owner_code" : payment ? "pay.payment_owner_code"
                            : object ? "f.employee_code" : "a.employee_code") + "=?");
                    values.add(p.employeeCode());
                }
                case "DEPARTMENT" -> {
                    if ("NONE".equals(c.departments().mode())) continue;
                }
                case "REGION" -> {
                    if (inventory || "NONE".equals(c.regions().mode())) continue;
                }
                case "WAREHOUSE" -> {
                    if ((!inventory && !order) || "NONE".equals(c.warehouses().mode())) continue;
                }
                case "ALL" -> {}
                default -> {
                    continue;
                }
            }
            boolean departmentOrder = "ORDER".equals(kind) && "DEPARTMENT".equals(c.scopeMode());
            // 到账按每笔回款自己的已确认归属过滤。下单人无权授予另一部门的回款明细。
            if (payment && ("DEPARTMENT".equals(c.scopeMode()) || "SELF".equals(c.scopeMode()))) {
                and.add("pay.payment_owner_evidence IS NOT NULL AND pay.payment_owner_code IS NOT NULL"
                        + " AND BINARY pay.payment_owner_code=BINARY f.owner_staff_code");
            }
            if (payment && !"NONE".equals(c.departments().mode()))
                and.add(path(c.departments(), c.includeDescendants(), "pay.payment_owner_department_id",
                        "pay_department.department_path", true, values));
            if (departmentOrder) {
                String frozenDepartment = path(c.departments(), c.includeDescendants(),
                        "a.department_id", "a.department_path", true, values);
                String publishedDepartment = path(c.departments(), c.includeDescendants(),
                        "f.performance_department_id", "order_department.department_path", true, values);
                values.add(p.tenantId().toString());
                String operatingDepartment = path(c.departments(), c.includeDescendants(),
                        "scope_city.department_id", "scope_city.department_path", true, values);
                // 先用冻结值，其次用已发布的业绩部门，缺失时沿用经营城市部门。
                and.add("((a.attribution_state='FROZEN' AND " + frozenDepartment + ") OR "
                        + "(a.attribution_state='REVIEW' AND f.performance_department_id IS NOT NULL AND " + publishedDepartment + ") OR "
                        + "(a.attribution_state='REVIEW' AND f.performance_department_id IS NULL"
                        + " AND EXISTS(SELECT 1 FROM bi_sales_contact_city_dim scope_city"
                        + " WHERE scope_city.tenant_id=? AND scope_city.region_code=f.region_code AND "
                        + operatingDepartment + ")))");
            }
            if (settlement && !"NONE".equals(c.departments().mode()))
                and.add(path(c.departments(), c.includeDescendants(), "f.department_id", "sd.department_path", true, values));
            if ((("ORDER".equals(kind) && !departmentOrder) || people) && !"NONE".equals(c.departments().mode()))
                and.add(
                        path(
                                c.departments(),
                                c.includeDescendants(),
                                "a.department_id",
                                "a.department_path",
                                true,
                                values));
            if ((customer || object) && !unlimited(c.departments())) {
                values.add(p.tenantId().toString());
                String department =
                        path(
                                c.departments(),
                                c.includeDescendants(),
                                "scope_employee.department_id",
                                "scope_employee.department_path",
                                true,
                                values);
                and.add(
                        "EXISTS(SELECT 1 FROM bi_source_hr_hr_employee scope_employee WHERE"
                                + " scope_employee.tenant_id=? AND scope_employee.employee_code="
                                + (object ? "f.employee_code" : "a.employee_code")
                                + " AND "
                                + department
                                + ")");
            }
            if (!inventory && !"NONE".equals(c.regions().mode()))
                and.add(
                        path(
                                c.regions(),
                                c.includeDescendants(),
                                object ? "f.city_code" : "a.region_code",
                                "a.region_path",
                                false,
                                values));
            if ((order || inventory) && !"NONE".equals(c.warehouses().mode()))
                and.add(
                        ids(
                                c.warehouses(),
                                inventory ? "f.warehouse_id" : "a.warehouse_id",
                                values));
            if (order && !settlement && !departmentOrder && !unrestricted(p)
                    && !(payment && Set.of("DEPARTMENT", "SELF").contains(c.scopeMode())))
                and.add("a.attribution_state='FROZEN'");
            if (and.isEmpty()) and.add("1=1");
            or.add("(" + String.join(" AND ", and) + ")");
            args.addAll(values);
        }
        String roles = or.isEmpty() ? "1=0" : "(" + String.join(" OR ", or) + ")";
        String region =
                "INVENTORY".equals(kind)
                        ? "1=1"
                        : path(
                                p.regionLimit(),
                                true,
                                "OBJECT".equals(kind) ? "f.city_code" : "a.region_code",
                                "a.region_path",
                                false,
                                args);
        boolean warehouse =
                "INVENTORY".equals(kind)
                        || ((Set.of("ORDER","PAYMENT","SETTLEMENT").contains(kind))
                                && p.clauses().stream()
                                        .anyMatch(
                                                c ->
                                                        !unlimited(c.warehouses())
                                                                || "WAREHOUSE"
                                                                        .equals(c.scopeMode())));
        String warehouses =
                warehouse
                        ? ids(
                                p.warehouseLimit(),
                                "INVENTORY".equals(kind) ? "f.warehouse_id" : "a.warehouse_id",
                                args)
                        : "1=1";
        return new Sql(
                "(" + roles + " AND " + region + " AND " + warehouses + ")", args);
    }

    private static String path(
            Limit limit,
            boolean descendants,
            String field,
            String path,
            boolean numeric,
            List<Object> args) {
        if ("ALL".equals(limit.mode())) return "1=1";
        if (!"SPECIFIED".equals(limit.mode()) || limit.references().isEmpty()) return "1=0";
        List<String> or = new ArrayList<>();
        for (String ref : limit.references()) {
            if (numeric && !ref.matches("[1-9][0-9]*")) continue;
            or.add(
                    descendants
                            ? "JSON_CONTAINS("
                                    + path
                                    + ","
                                    + (numeric ? "CAST(? AS JSON)" : "JSON_QUOTE(?)")
                                    + ")"
                            : field + "=?");
            args.add(ref);
        }
        return or.isEmpty() ? "1=0" : "(" + String.join(" OR ", or) + ")";
    }

    private static String ids(Limit l, String field, List<Object> args) {
        if ("ALL".equals(l.mode())) return "1=1";
        if (!"SPECIFIED".equals(l.mode()) || l.references().isEmpty()) return "1=0";
        args.addAll(l.references());
        return field
                + " IN ("
                + String.join(",", Collections.nCopies(l.references().size(), "?"))
                + ")";
    }

    /** 员工目标代表完整目标，只有全部已知归属都可见时才展示，不能拿部分业绩对比完整目标。 */
    private static Sql targetPredicate(SupplyAuthorizationView p) {
        if (unrestricted(p)) return new Sql("1=1", List.of());
        var city = predicate(p, "CITY");
        var employee = predicate(p, "OBJECT");
        String covered =
                employee.text()
                        .replace("f.city_code", "fp.region_code")
                        .replace("f.employee_code", "fp.employee_code")
                        .replace("a.region_path", "fp.region_path");
        var args = new ArrayList<Object>(city.args());
        args.addAll(employee.args());
        return new Sql(
                "((f.dimension_type='CITY' AND EXISTS(SELECT 1 FROM bi_sales_contact_city_dim c"
                        + " LEFT JOIN bi_region_authority a ON a.tenant_id=c.tenant_id AND"
                        + " a.region_code=c.source_region_code WHERE c.tenant_id=f.tenant_id AND"
                        + " c.region_code=f.dimension_code AND "
                        + city.text()
                                .replace("a.department_id", "c.department_id")
                                .replace("a.department_path", "c.department_path")
                        + ")) OR (f.dimension_type='SALES_OWNER' AND EXISTS(SELECT 1 FROM"
                        + " bi_employee_target_footprint fp WHERE fp.tenant_id=f.tenant_id AND"
                        + " fp.employee_code=f.dimension_code) AND NOT EXISTS(SELECT 1 FROM"
                        + " bi_employee_target_footprint fp WHERE fp.tenant_id=f.tenant_id AND"
                        + " fp.employee_code=f.dimension_code AND NOT COALESCE("
                        + covered
                        + ",FALSE))))",
                args);
    }

    private static Sql customerRegion(Sql authorized, String code) {
        return customerRegion(authorized, code, "a");
    }

    private static Sql customerRegion(Sql authorized, String code, String alias) {
        if (code == null) return authorized;
        var args = new ArrayList<>(authorized.args());
        args.add(code);
        args.add(code);
        return new Sql("(" + authorized.text() + ") AND (" + alias + ".region_code=? OR JSON_CONTAINS(" + alias + ".region_path,JSON_QUOTE(?)))", args);
    }

    /** 显式 CTE 覆盖所有业务事实，嵌套查询、排行、分页和汇总都只能读取过滤后的行。 */
    public static Sql ctes(SupplyAuthorizationView p) {
        return ctes(p, false);
    }

    public static Sql ctes(SupplyAuthorizationView p, boolean settlements) {
        var customerRegion = CustomerRegionSelection.current();
        List<String> ctes = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        String tenant = p.tenantId().toString();
        // 客户地区筛选使用 CRM 当前归属；订单授权仍独立使用原始订单归属快照。
        ctes.add("bi_order_customer_region AS (SELECT o.tenant_id,o.order_id,"
                + "COALESCE(c.region_code,a.region_code) region_code,"
                + "CASE WHEN c.region_code IS NOT NULL THEN c.region_path ELSE a.region_path END region_path"
                + " FROM bi_sales_order_fact o LEFT JOIN bi_customer_authority c"
                + " ON c.tenant_id=o.tenant_id AND c.customer_id=o.customer_id"
                + " LEFT JOIN bi_order_authority a ON a.tenant_id=o.tenant_id AND a.order_id=o.order_id"
                + " WHERE o.tenant_id=?)");
        args.add(tenant);
        if (settlements) {
            // 业绩本人/部门取回款时归属，地区/仓库仍受原订单授权和客户地区条件限制。
            args.add(tenant);
            args.add(tenant);
            add(ctes, args, tenant, "bi_settlement_contribution",
                    "LEFT JOIN bi_order_authority a ON a.tenant_id=? AND a.order_id=f.order_id "
                    + "LEFT JOIN bi_sales_contact_city_dim sd ON sd.tenant_id=? AND sd.department_id=f.department_id "
                    + "LEFT JOIN bi_order_customer_region cr ON cr.tenant_id=a.tenant_id AND cr.order_id=f.order_id",
                    customerRegion(predicate(p, "SETTLEMENT"), customerRegion, "cr"));
        }
        add(
                ctes,
                args,
                tenant,
                "bi_sales_order_fact",
                "LEFT JOIN bi_order_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.order_id=f.order_id LEFT JOIN bi_source_hr_hr_department order_department"
                        + " ON order_department.tenant_id=f.tenant_id AND order_department.id=f.performance_department_id"
                        + " AND order_department.deleted=0 LEFT JOIN bi_order_customer_region cr"
                        + " ON cr.tenant_id=f.tenant_id AND cr.order_id=f.order_id",
                customerRegion(predicate(p, "ORDER"), customerRegion, "cr"));
        add(
                ctes,
                args,
                tenant,
                "bi_sales_order_line_fact",
                "",
                new Sql(
                        "EXISTS(SELECT 1 FROM bi_sales_order_fact o WHERE o.tenant_id=f.tenant_id"
                                + " AND o.order_id=f.order_id)",
                        List.of()));
        add(
                ctes,
                args,
                tenant,
                "bi_sales_payment_fact",
                "LEFT JOIN bi_source_order_order_payment_record pay ON pay.tenant_id=f.tenant_id"
                        + " AND pay.id=f.payment_id AND pay.order_id=f.order_id AND pay.deleted=0"
                        + " LEFT JOIN bi_source_hr_hr_department pay_department ON pay_department.tenant_id=f.tenant_id"
                        + " AND pay_department.id=pay.payment_owner_department_id AND pay_department.deleted=0"
                        + " LEFT JOIN bi_order_authority a ON a.tenant_id=f.tenant_id AND a.order_id=f.order_id"
                        + " LEFT JOIN bi_order_customer_region cr ON cr.tenant_id=f.tenant_id AND cr.order_id=f.order_id",
                customerRegion(predicate(p, "PAYMENT"), customerRegion, "cr"));
        add(
                ctes,
                args,
                tenant,
                "bi_customer_dim",
                "LEFT JOIN bi_customer_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.customer_id=f.customer_id",
                customerRegion(predicate(p, "CUSTOMER"), customerRegion));
        var employee = predicate(p, "EMPLOYEE");
        add(
                ctes,
                args,
                tenant,
                "bi_employee_dim",
                "LEFT JOIN bi_sales_contact_city_dim employee_city"
                        + " ON employee_city.tenant_id=f.tenant_id AND employee_city.region_code=f.region_code"
                        + " LEFT JOIN bi_region_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.region_code=COALESCE(employee_city.source_region_code,f.region_code)",
                new Sql(
                        employee.text()
                                .replace("a.employee_code", "f.employee_code")
                                .replace("a.department_id", "f.department_id")
                                .replace("a.department_path", "f.department_path"),
                        employee.args()));
        var visit = predicate(p, "VISIT");
        add(
                ctes,
                args,
                tenant,
                "bi_sales_contact_fact",
                "LEFT JOIN bi_region_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.region_code=f.region_code LEFT JOIN bi_source_hr_hr_employee e ON"
                        + " e.tenant_id=f.tenant_id AND e.employee_code=f.owner_staff_code",
                new Sql(
                        visit.text()
                                .replace("a.employee_code", "f.owner_staff_code")
                                .replace("a.department_id", "e.department_id")
                                .replace("a.department_path", "e.department_path"),
                        visit.args()));
        var city = predicate(p, "CITY");
        // 本人范围可按可见订单定位部门。跨部门历史订单只贡献业绩，不给部门角色增加可选组织。
        boolean selfOnly = p.clauses().stream().anyMatch(c -> "ANALYTICS".equals(c.objectType())
                && "SELF".equals(c.scopeMode())) && p.clauses().stream().noneMatch(c ->
                "ANALYTICS".equals(c.objectType()) && "DEPARTMENT".equals(c.scopeMode()));
        add(
                ctes,
                args,
                tenant,
                "bi_sales_contact_city_dim",
                "LEFT JOIN bi_region_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.region_code=f.source_region_code",
                new Sql(
                        "("
                                + city.text()
                                        .replace("a.department_id", "f.department_id")
                                        .replace("a.department_path", "f.department_path")
                                + (selfOnly ? " OR EXISTS(SELECT 1 FROM bi_sales_order_fact v WHERE"
                                + " v.tenant_id=f.tenant_id AND v.region_code=f.region_code)" : "") + ")",
                        city.args()));
        add(
                ctes,
                args,
                tenant,
                "bi_customer_attribute_current",
                "",
                new Sql(
                        "EXISTS(SELECT 1 FROM bi_customer_dim c WHERE c.tenant_id=f.tenant_id AND"
                                + " c.customer_id=f.customer_id)",
                        List.of()));
        for (String table : List.of("bi_inventory_balance_current", "bi_inventory_operation_fact"))
            add(ctes, args, tenant, table, "", predicate(p, "INVENTORY"));
        add(
                ctes,
                args,
                tenant,
                "bi_city_cost_record",
                "LEFT JOIN bi_region_authority a ON a.tenant_id=f.tenant_id AND"
                    + " a.region_code=f.region_code LEFT JOIN bi_sales_contact_city_dim"
                    + " city_department ON city_department.tenant_id=f.tenant_id AND"
                    + " city_department.region_code=f.region_code",
                new Sql(
                        city.text()
                                .replace("a.department_id", "city_department.department_id")
                                .replace("a.department_path", "city_department.department_path"),
                        city.args()));
        add(
                ctes,
                args,
                tenant,
                "bi_operating_action",
                "LEFT JOIN bi_region_authority a ON a.tenant_id=f.tenant_id AND"
                        + " a.region_code=f.city_code",
                predicate(p, "OBJECT"));
        add(
                ctes,
                args,
                tenant,
                "bi_operating_action_event",
                "",
                new Sql(
                        "EXISTS(SELECT 1 FROM bi_operating_action v WHERE v.tenant_id=f.tenant_id"
                                + " AND v.id=f.action_id)",
                        List.of()));
        ctes.add(
                "bi_employee_target_footprint AS (SELECT"
                    + " tenant_id,employee_code,region_code,region_path FROM bi_customer_authority"
                    + " WHERE tenant_id=? UNION SELECT"
                    + " tenant_id,employee_code,region_code,region_path FROM bi_order_authority"
                    + " WHERE tenant_id=? UNION SELECT e.tenant_id,e.employee_code,c.region_code,a.region_path"
                    + " FROM bi_source_hr_hr_employee e JOIN bi_sales_contact_city_dim c ON c.tenant_id=e.tenant_id"
                    + " AND (e.department_id=c.department_id OR REPLACE(REPLACE(REPLACE(e.department_path,'[',','),']',','),' ','') LIKE CONCAT('%,',c.department_id,',%'))"
                    + " LEFT JOIN bi_region_authority a ON a.tenant_id=c.tenant_id AND a.region_code=c.source_region_code"
                    + " WHERE e.tenant_id=?)");
        args.add(tenant);
        args.add(tenant);
        args.add(tenant);
        var targets=targetPredicate(p);
        ctes.add("bi_target_subject AS (SELECT f.* FROM (SELECT tenant_id,'CITY' dimension_type,region_code dimension_code FROM bi_sales_contact_city_dim UNION ALL SELECT tenant_id,'SALES_OWNER',employee_code FROM bi_employee_dim) f WHERE f.tenant_id=? AND " + targets.text() + ")");
        args.add(tenant); args.addAll(targets.args());
        for (String table :
                List.of(
                        "bi_reconciliation_review",
                        "bi_supply_reconciliation_current",
                        "bi_feishu_legacy_archive",
                        "bi_etl_run",
                        "bi_etl_checkpoint"))
            add(ctes, args, tenant, table, "", new Sql(unrestricted(p) ? "1=1" : "1=0", List.of()));
        for (String table :
                List.of("bi_product_dim", "bi_product_category_dim", "bi_product_category_closure"))
            add(ctes, args, tenant, table, "", new Sql("1=1", List.of()));
        return new Sql(String.join(",", ctes), args);
    }

    private static void add(
            List<String> ctes,
            List<Object> args,
            String tenant,
            String table,
            String join,
            Sql filter) {
        ctes.add(
                table
                        + " AS (SELECT f.* FROM "
                        + table
                        + " f "
                        + join
                        + " WHERE f.tenant_id=? AND "
                        + filter.text()
                        + ")");
        args.add(tenant);
        args.addAll(filter.args());
    }
}
