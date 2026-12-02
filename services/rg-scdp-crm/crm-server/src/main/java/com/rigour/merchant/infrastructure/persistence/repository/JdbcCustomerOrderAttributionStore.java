package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.api.v1.model.CustomerOrderAttributionView;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** 在线读取所属服务，带版本摘要；调用方在提交前重读核验，不使用旧缓存兜底。 */
@Repository
public class JdbcCustomerOrderAttributionStore implements CustomerOrderAttributionStore {
    private final JdbcTemplate jdbc;
    private final CrmEmployeeClient employees;

    public JdbcCustomerOrderAttributionStore(JdbcTemplate jdbc, CrmEmployeeClient employees) {
        this.jdbc = jdbc;
        this.employees = employees;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private HrEmployeeDirectoryClient directory;

    @Override
    public com.rigour.merchant.api.v1.model.CustomerCityManagerView cityManager(String tenant, long id) {
        var areas = jdbc.queryForList("SELECT a.area_name FROM crm_customer c JOIN crm_customer_area a"
                + " ON a.tenant_id=UUID_TO_BIN(c.tenant_id) AND a.area_code COLLATE utf8mb4_general_ci=c.region_code"
                + " WHERE c.tenant_id=? AND c.id=? AND c.deleted=0 AND c.status_code='ACTIVE'"
                + " AND a.deleted=0 AND a.status='ACTIVE'", String.class, tenant,id);
        if (areas.size()!=1) throw new BusinessException(ErrorCode.CONFLICT,"门店经营城市尚未确认，不能默认指定城市总",List.of());
        var managers = directory.cityManagers(com.rigour.merchant.application.service.CrmMasterDataSyncService
                .tenantServiceCaller(UUID.fromString(tenant)), areas);
        var manager = managers.get(areas.getFirst());
        if (manager == null) throw new BusinessException(ErrorCode.CONFLICT,"经营城市缺少唯一有效城市负责人，请维护组织架构",List.of());
        return new com.rigour.merchant.api.v1.model.CustomerCityManagerView(tenant,id,manager.employeeCode(),
                manager.employeeName(),manager.departmentId(),manager.departmentName(),
                "订货宝订单未设置业务员，按"+manager.departmentName()+"城市负责人默认归属："+manager.employeeName());
    }

    @Override
    public CustomerOrderAttributionView read(String tenant, long id) {
        var rows =
                jdbc.queryForList(
                        "SELECT"
                            + " customer_code,customer_name,owner_employee_code,region_code,revision,status_code,owner_revision,region_revision"
                            + " FROM crm_customer WHERE tenant_id=? AND id=? AND deleted=0",
                        tenant,
                        id);
        if (rows.size() != 1) throw new BusinessException(ErrorCode.NOT_FOUND, "客户不存在", List.of());
        // 批次可以包含其他待核对客户；只阻止当前主来源未完成同步的客户使用旧归属。
        Long unresolved = jdbc.queryForObject("""
                SELECT COUNT(*) FROM crm_source_binding b JOIN crm_customer c ON c.party_id=b.target_id
                 WHERE c.tenant_id=? AND c.id=? AND c.deleted=0 AND b.tenant_id=UUID_TO_BIN(?)
                   AND b.source_system=? AND b.source_object_type='CUSTOMER' AND b.deleted=0
                   AND b.primary_customer_source_id IS NULL AND b.binding_status<>'RESOLVED'
                """, Long.class, tenant, id, tenant, com.rigour.shared.core.sync.ExternalSourceCodes.DOMAIN_DINGHUOBAO);
        if (unresolved != null && unresolved > 0)
            throw new BusinessException(ErrorCode.CONFLICT, "客户来源归属尚未核对，不能使用旧业务员", List.of());
        var row = rows.getFirst();
        String employee = (String) row.get("owner_employee_code"),
                region = (String) row.get("region_code");
        var owner = employee == null ? null : employees.owner(tenant, employee);
        List<String> path = new ArrayList<>();
        List<String> versions = new ArrayList<>();
        String next = region, reason = null;
        while (next != null) {
            if (path.contains(next) || path.size() >= 100) {
                reason = "客户归属地区层级无效";
                break;
            }
            var areas =
                    jdbc.queryForList(
                            "SELECT area_code,parent_area_code,status,revision FROM"
                                + " crm_customer_area WHERE tenant_id=UUID_TO_BIN(?) AND"
                                + " area_code=? AND deleted=0",
                            tenant,
                            next);
            if (areas.size() != 1 || !"ACTIVE".equals(areas.getFirst().get("status"))) {
                reason = "客户归属地区未启用或不存在";
                break;
            }
            var area = areas.getFirst();
            path.add(next);
            versions.add(next + ":" + area.get("revision"));
            next = (String) area.get("parent_area_code");
        }
        if (!"ACTIVE".equals(row.get("status_code"))) reason = "客户未启用";
        else if (region == null) reason = "客户尚未分配经营归属地区";
        else if (owner == null) reason = "客户尚未分配主责员工";
        else if (!owner.usable()) reason = owner.unavailableReason();
        else if (owner.departmentId() == null || owner.departmentAncestorIds().isEmpty())
            reason = "主责员工尚未建立有效部门归属";
        long revision = ((Number) row.get("revision")).longValue();
        String version =
                hash(
                        tenant
                                + "|"
                                + id
                                + "|"
                                + revision
                                + "|"
                                + row.get("owner_revision")
                                + "|"
                                + row.get("region_revision")
                                + "|"
                                + versions
                                + "|"
                                + owner);
        // HR 调用期间 CRM 已变化时拒绝交付混合版本。
        Long current =
                jdbc.queryForObject(
                        "SELECT revision FROM crm_customer WHERE tenant_id=? AND id=? AND"
                            + " deleted=0",
                        Long.class,
                        tenant,
                        id);
        if (current == null || current != revision)
            throw new BusinessException(ErrorCode.CONFLICT, "客户已变更，请重新获取归属", List.of());
        return new CustomerOrderAttributionView(
                tenant,
                id,
                (String) row.get("customer_code"),
                (String) row.get("customer_name"),
                employee,
                owner == null ? null : owner.name(),
                owner == null ? null : owner.departmentId(),
                owner == null ? null : owner.departmentName(),
                owner == null ? List.of() : owner.departmentAncestorIds(),
                region,
                path,
                version,
                revision,
                owner == null ? 0 : owner.revision(),
                owner == null ? 0 : owner.organizationVersion(),
                Instant.now(),
                reason == null,
                reason);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
