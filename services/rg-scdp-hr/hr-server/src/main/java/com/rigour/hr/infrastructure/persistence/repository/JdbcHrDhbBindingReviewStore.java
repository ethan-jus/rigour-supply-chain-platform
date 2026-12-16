package com.rigour.hr.infrastructure.persistence.repository;
import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrDhbBindingReviewStore;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
@Repository
public class JdbcHrDhbBindingReviewStore implements HrDhbBindingReviewStore {
    private final JdbcTemplate jdbc;
    private final HrDataScope scopes;
    @org.springframework.beans.factory.annotation.Autowired
    private JdbcHrOrganizationStore organization;
    public JdbcHrDhbBindingReviewStore(JdbcTemplate jdbc,HrDataScope scopes) { this.jdbc=jdbc; this.scopes=scopes; }
    @Override @Transactional
    public List<DhbEmployeeBindingBatch.Outcome> reconcile(String tenant, DhbEmployeeBindingBatch batch, String actor) {
        organization.lockForSource(tenant);
        String connector = batch.connectorId().toString();
        var result = new ArrayList<DhbEmployeeBindingBatch.Outcome>();
        var phones = batch.staff().stream().collect(java.util.stream.Collectors.groupingBy(
                s -> mobile(s.mobile()), java.util.stream.Collectors.counting()));
        var open = new HashMap<String,Map<String,Object>>();
        jdbc.queryForList("SELECT * FROM hr_dhb_unmatched_staff WHERE tenant_id=? AND connector=? AND active_slot=1 FOR UPDATE",
                tenant,connector).forEach(row -> open.put((String)row.get("staff_id"),row));
        for (var s : batch.staff()) {
            // 已确认、待复核及已移除的来源身份都不能被自动改绑或重新启用。
            var existing = jdbc.queryForList("SELECT employee_code,review_required,deleted FROM hr_employee_source_binding "
                    + "WHERE tenant_id=? AND source_system='DINGHUOBAO' AND source_tenant_key=? AND source_employee_id=?",
                    tenant, connector, s.sourceId());
            if (!existing.isEmpty()) {
                result.add(new DhbEmployeeBindingBatch.Outcome(s.sourceId(),
                        Objects.toString(existing.getFirst().get("employee_code"), null), "PRESERVED", "保留已有来源关联及人工复核状态"));
                continue;
            }
            String phone = mobile(s.mobile());
            String identity = hash(String.join("\u001f",s.name(),s.department(),s.accountName(),phone));
            var previous = open.get(s.sourceId());
            if (previous!=null && identity.equals(previous.get("identity_hash")) && "IGNORED".equals(previous.get("state"))) {
                open.remove(s.sourceId());
                result.add(new DhbEmployeeBindingBatch.Outcome(s.sourceId(),null,"IGNORED","已人工忽略"));
                continue;
            }
            var candidates = phone.isEmpty() ? List.<Map<String,Object>>of() : jdbc.queryForList(
                    "SELECT id,employee_code,employee_name,department_name_snapshot,employment_status FROM hr_employee "
                            + "WHERE tenant_id=? AND mobile=? AND deleted=0 FOR UPDATE", tenant, phone);
            Long candidate = null;
            String reason = phone.isEmpty() ? "手机号无效" : phones.get(phone)>1 ? "多个订货宝账号共用手机号"
                    : candidates.isEmpty() ? "HR 中无同手机号员工" : "HR 手机号对应多名员工";
            if (!phone.isEmpty() && phones.get(phone) == 1 && candidates.size() == 1) {
                var e = candidates.getFirst();
                String code = Objects.toString(e.get("employee_code"));
                boolean sameName = !s.name().isBlank() && s.name().strip().equals(Objects.toString(e.get("employee_name"), "").strip());
                if (sameName && "LEFT".equals(e.get("employment_status"))) {
                    result.add(new DhbEmployeeBindingBatch.Outcome(s.sourceId(),null,"LEFT","员工已离职，保留历史"));
                    continue;
                }
                boolean active = "ACTIVE".equals(e.get("employment_status"));
                if (active) candidate = ((Number)e.get("id")).longValue();
                reason = !active ? "员工未在职" : !sameName ? "手机号匹配，姓名不同" : "手机号匹配，部门不同或缺失";
                String department = s.department().strip();
                if (sameName && active && !department.isEmpty()
                        && (department.equals(e.get("department_name_snapshot"))
                            || "大客户部".equals(department) && "KA销售部".equals(e.get("department_name_snapshot")))) {
                    Long bound = jdbc.queryForObject("SELECT COUNT(*) FROM hr_employee_source_binding WHERE tenant_id=? "
                            + "AND source_system='DINGHUOBAO' AND source_tenant_key=? AND employee_code=?", Long.class, tenant, connector, code);
                    if (bound == 0) {
                        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
                        byte[] connectorBytes = connectorBytes(batch.connectorId());
                        jdbc.update("INSERT INTO hr_employee_source_binding(tenant_id,employee_code,connector_id,source_system,source_tenant_key,"
                                + "source_employee_id,source_account_name,source_employee_name,source_mobile,source_payload_hash,source_payload_json,"
                                + "review_required,review_version,created_by,updated_by,created_time,updated_time,deleted) "
                                + "VALUES(?,?,?,'DINGHUOBAO',?,?,?,?,?,?,?,0,1,?,?,?,?,0)", tenant, code, connectorBytes, connector,
                                s.sourceId(), s.accountName(), s.name(), phone, hash(s.payloadJson()), s.payloadJson(), actor, actor, now, now);
                        Long id = jdbc.queryForObject("SELECT id FROM hr_employee_source_binding WHERE tenant_id=? AND source_system='DINGHUOBAO' "
                                + "AND source_tenant_key=? AND source_employee_id=?", Long.class, tenant, connector, s.sourceId());
                        reason = "完整订货宝目录与HR核对：唯一手机号、姓名、部门一致且在职；仅新增账号关联，保留HR主档";
                        jdbc.update("INSERT INTO hr_dhb_binding_review_audit(tenant_id,binding_id,before_employee_code,after_employee_code,"
                                + "source_employee_name,source_mobile,source_account_name,review_reason,actor_id,reviewed_at,review_version) "
                                + "VALUES(?,?,'',?,?,?,?,?,?,?,1)", tenant, id, code, s.name(), phone, s.accountName(), reason, actor, now);
                        result.add(new DhbEmployeeBindingBatch.Outcome(s.sourceId(), code, "LINKED", reason));
                        continue;
                    }
                    reason = "员工已有其他订货宝账号关联，需人工确认";
                }
            }
            if (candidate==null && candidates.isEmpty() && !s.name().isBlank()) {
                var same = jdbc.queryForList("SELECT id FROM hr_employee WHERE tenant_id=? AND employee_name=? AND employment_status='ACTIVE' AND deleted=0",
                        Long.class,tenant,s.name().strip());
                if (same.size()==1) {
                    candidate=same.getFirst();
                    reason="有同名在职员工，手机号不同，请核实是否为同一人";
                }
            }
            if (previous!=null && identity.equals(previous.get("identity_hash")) && reason.equals(previous.get("reason"))
                    && Objects.equals(previous.get("candidate_id"),candidate)) open.remove(s.sourceId());
            else {
                if (previous!=null) retire(tenant,open.remove(s.sourceId()));
                jdbc.update("INSERT INTO hr_dhb_unmatched_staff(tenant_id,connector,staff_id,identity_hash,source_name,account_name,mobile,"
                        + "department,reason,candidate_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                        tenant,connector,s.sourceId(),identity,s.name(),s.accountName(),phone,s.department(),reason,candidate,java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            }
            result.add(new DhbEmployeeBindingBatch.Outcome(s.sourceId(), null, "UNMATCHED", reason));
        }
        open.values().forEach(row -> retire(tenant,row));
        return List.copyOf(result);
    }
    private static byte[] connectorBytes(UUID id) {
        return java.nio.ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    private void retire(String tenant, Map<String,Object> row) {
        jdbc.update("UPDATE hr_dhb_unmatched_staff SET active_slot=NULL WHERE tenant_id=? AND id=?",tenant,row.get("id"));
    }

    @Override
    public List<Unmatched> unmatched(String tenant) {
        if (!scopes.fullEmployeeDirectory("hr:employee:read")) return List.of();
        return jdbc.query("""
                SELECT u.*,e.employee_name,e.department_name_snapshot FROM hr_dhb_unmatched_staff u
                LEFT JOIN hr_employee e ON e.tenant_id=u.tenant_id AND e.id=u.candidate_id AND e.deleted=0
                WHERE u.tenant_id=? AND u.active_slot=1 AND u.state='PENDING' ORDER BY u.id
                """,(r,i)->new Unmatched(r.getLong("id"),r.getString("staff_id"),r.getString("source_name"),
                r.getString("account_name"),r.getString("department"),r.getString("mobile"),r.getString("reason"),
                r.getObject("candidate_id",Long.class),r.getString("employee_name"),r.getString("department_name_snapshot")),tenant);
    }

    @Override @Transactional
    public void decide(String tenant, long id, Decision decision, String actor) {
        if (!scopes.fullEmployeeDirectory("hr:employee:update"))
            throw new com.rigour.shared.context.AuthorizationDeniedException("hr:employee:update");
        organization.lockForSource(tenant);
        var rows=jdbc.queryForList("SELECT * FROM hr_dhb_unmatched_staff WHERE tenant_id=? AND id=? "
                + "AND active_slot=1 AND state='PENDING' FOR UPDATE",tenant,id);
        if (rows.isEmpty()) throw new BusinessException(ErrorCode.CONFLICT,"账号已处理或发生变化，请刷新",List.of());
        var u=rows.getFirst();
        String connector=(String)u.get("connector");
        if (!jdbc.queryForList("SELECT id FROM hr_employee_source_binding WHERE tenant_id=? AND source_system='DINGHUOBAO' "
                + "AND source_tenant_key=? AND source_employee_id=? FOR UPDATE",tenant,connector,u.get("staff_id")).isEmpty())
            throw new BusinessException(ErrorCode.CONFLICT,"订货宝账号已有绑定记录，请先复核",List.of());
        String code=null;
        if (!decision.ignore()) {
            scopes.requireEmployee(tenant,decision.employeeId(),"hr:employee:update");
            var targets=jdbc.queryForList("SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=? AND employment_status='ACTIVE' "
                    + "AND deleted=0 FOR UPDATE",String.class,tenant,decision.employeeId());
            if (targets.size()!=1) throw new BusinessException(ErrorCode.CONFLICT,"请选择在职员工",List.of());
            code=targets.getFirst();
            jdbc.update("""
                    INSERT INTO hr_employee_source_binding(tenant_id,employee_code,connector_id,source_system,source_tenant_key,
                      source_employee_id,source_account_name,source_employee_name,source_mobile,review_required,review_version,created_by,updated_by)
                    VALUES(?,?,?,'DINGHUOBAO',?,?,?,?,?,0,1,?,?)
                    """,tenant,code,connectorBytes(UUID.fromString(connector)),connector,u.get("staff_id"),u.get("account_name"),u.get("source_name"),u.get("mobile"),actor,actor);
            jdbc.update("""
                    INSERT INTO hr_dhb_binding_review_audit(tenant_id,binding_id,before_employee_code,after_employee_code,
                      source_employee_name,source_mobile,source_account_name,review_reason,actor_id,reviewed_at,review_version)
                    SELECT tenant_id,id,'',employee_code,source_employee_name,source_mobile,source_account_name,?,?,?,1
                    FROM hr_employee_source_binding WHERE tenant_id=? AND source_system='DINGHUOBAO'
                      AND source_tenant_key=? AND source_employee_id=?
                    """,decision.reason(),actor,java.time.LocalDateTime.now(java.time.ZoneOffset.UTC),tenant,connector,u.get("staff_id"));
        }
        jdbc.update("UPDATE hr_dhb_unmatched_staff SET state=?,decision=?,actor=?,target_code=?,handled_at=? "
                + "WHERE tenant_id=? AND id=?",decision.ignore()?"IGNORED":"LINKED",decision.reason().strip(),actor,code,java.time.LocalDateTime.now(java.time.ZoneOffset.UTC),tenant,id);
    }
    private static String mobile(String value) {
        return com.rigour.hr.api.v1.HrEmployeeProjectionApi.IdentityLookup.normalizedMobile(value);
    }
    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    @Override
    public List<DhbBindingReviewView> pending(String tenant) {
        var p=scopes.employeePredicate("hr:employee:read","e.");
        var args=new ArrayList<Object>(); args.add(tenant); args.addAll(p.args());
        return jdbc.query("SELECT b.*,e.id employee_id,e.employee_name,e.mobile,e.department_name_snapshot "
                + "FROM hr_employee_source_binding b JOIN hr_employee e ON e.tenant_id=b.tenant_id AND e.employee_code=b.employee_code "
                + "WHERE b.tenant_id=? AND b.source_system='DINGHUOBAO' AND b.deleted=0 AND e.deleted=0 "
                + "AND b.review_required=1 AND " + p.sql() + " ORDER BY b.id",
                (r,n)->new DhbBindingReviewView(r.getLong("id"),r.getLong("review_version"),r.getLong("employee_id"),
                        r.getString("employee_code"),r.getString("employee_name"),r.getString("mobile"),r.getString("department_name_snapshot"),
                        r.getString("source_employee_id"),r.getString("source_account_name"),r.getString("source_employee_name"),
                        r.getString("source_mobile"),r.getString("review_reason")),args.toArray());
    }
    @Override @Transactional
    public void confirm(String tenant,long bindingId,DhbBindingReviewCommand command,String actor) {
        var bindings=jdbc.queryForList("SELECT * FROM hr_employee_source_binding WHERE tenant_id=? AND id=? "
                + "AND source_system='DINGHUOBAO' AND deleted=0 FOR UPDATE",tenant,bindingId);
        if(bindings.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND,"员工关联不存在",List.of());
        var b=bindings.getFirst();
        var current=jdbc.queryForList("SELECT id FROM hr_employee WHERE tenant_id=? AND employee_code=? AND deleted=0",tenant,b.get("employee_code"));
        if(current.isEmpty()) throw new BusinessException(ErrorCode.CONFLICT,"原员工已变更，请重新核对",List.of());
        scopes.requireEmployee(tenant,((Number)current.getFirst().get("id")).longValue(),"hr:employee:update");
        scopes.requireEmployee(tenant,command.targetEmployeeId(),"hr:employee:update");
        String target=jdbc.queryForObject("SELECT employee_code FROM hr_employee WHERE tenant_id=? AND id=? AND deleted=0",String.class,tenant,command.targetEmployeeId());
        int changed=jdbc.update("UPDATE hr_employee_source_binding SET employee_code=?,review_required=0,review_reason=NULL,"
                + "review_version=review_version+1,updated_by=?,updated_time=UTC_TIMESTAMP(6) "
                + "WHERE tenant_id=? AND id=? AND review_version=? AND review_required=1 AND deleted=0",
                target,actor,tenant,bindingId,command.expectedVersion());
        if(changed!=1) throw new BusinessException(ErrorCode.CONFLICT,"关联已更新，请刷新后重新核对",List.of());
        jdbc.update("INSERT INTO hr_dhb_binding_review_audit(tenant_id,binding_id,before_employee_code,after_employee_code,"
                + "source_employee_name,source_mobile,source_account_name,review_reason,actor_id,reviewed_at,review_version) "
                + "VALUES(?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),?)",tenant,bindingId,b.get("employee_code"),target,
                b.get("source_employee_name"),b.get("source_mobile"),b.get("source_account_name"),b.get("review_reason"),actor,command.expectedVersion());
    }
}
