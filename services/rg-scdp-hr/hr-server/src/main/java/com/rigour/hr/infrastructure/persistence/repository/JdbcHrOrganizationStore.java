package com.rigour.hr.infrastructure.persistence.repository;

import static com.rigour.hr.infrastructure.persistence.mapper.HrPayrollReferenceMapper.FIRST_ASSIGNMENT;
import static com.rigour.hr.infrastructure.persistence.mapper.HrPayrollReferenceMapper.PAYROLL_ASSIGNMENT_START;
import static com.rigour.hr.infrastructure.persistence.mapper.HrPayrollReferenceMapper.PAYROLL_ASSIGNMENT_START_FOR_WRITE;
import static com.rigour.hr.infrastructure.persistence.mapper.HrPayrollReferenceMapper.PAYROLL_ENTRY_DAY_START;

import com.rigour.hr.api.v1.model.*;
import com.rigour.hr.application.port.out.HrOrganizationStore;
import com.rigour.hr.domain.code.HrBusinessCodeRules;
import com.rigour.hr.domain.organization.DepartmentTree;
import com.rigour.shared.core.code.BusinessCodeGenerator;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/** HR 单库事务维护部门、员工主任职和历史；组织锁串行化树移动与任职变更。 */
@Repository
public class JdbcHrOrganizationStore implements HrOrganizationStore {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final com.rigour.hr.infrastructure.persistence.mapper.HrEmployeeMapper employeeMapper;
    private final TransactionTemplate tx;
    private final HrDataScope scopes;
    private final com.rigour.hr.application.port.out.HrAuditActorNameResolver actorNames;
    private final BusinessCodeGenerator codes = new BusinessCodeGenerator();

    public JdbcHrOrganizationStore(
            JdbcTemplate jdbc, PlatformTransactionManager manager, HrDataScope scopes,
            com.rigour.hr.application.port.out.HrAuditActorNameResolver actorNames,
            com.rigour.hr.infrastructure.persistence.mapper.HrEmployeeMapper employeeMapper) {
        this.employeeMapper = employeeMapper;
        this.actorNames = actorNames;
        this.scopes = scopes;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    private void lock(String tenant) {
        jdbc.update(
                "INSERT INTO hr_organization_state(tenant_id) VALUES(?) ON DUPLICATE KEY UPDATE"
                    + " tenant_id=tenant_id",
                tenant);
        jdbc.queryForObject(
                "SELECT version FROM hr_organization_state WHERE tenant_id=? FOR UPDATE",
                Long.class,
                tenant);
    }

    /** 来源同步复用同一租户组织锁，不能与本地任职变更并发覆盖。调用者已开启 HR 事务。 */
    void lockForSource(String tenant) {
        lock(tenant);
    }

    record PreviousAssignment(
            String status, LocalDateTime leaveDate, Long departmentId, String positionCode,
            LocalDateTime entryDate) {
        PreviousAssignment(
                String status, LocalDateTime leaveDate, Long departmentId, String positionCode) {
            this(status, leaveDate, departmentId, positionCode, null);
        }
    }

    void sourceEmployeeChanged(
            String tenant,
            String employee,
            PreviousAssignment previous,
            String currentStatus,
            Instant leaveDate,
            boolean changedDepartmentOrPosition,
            String actor) {
        String previousStatus = previous == null ? null : previous.status();
        boolean active = "ACTIVE".equals(currentStatus);
        if (!Objects.equals(previousStatus, currentStatus)
                || active && (changedDepartmentOrPosition || !hasOpenAssignment(tenant, employee))) {
            var now = assignmentClock();
            boolean restored = active && restoreScheduledAssignment(tenant, employee, previous, now);
            if (!restored || changedDepartmentOrPosition)
                closeAssignment(tenant, employee, closingTime(currentStatus, leaveDate, now));
            if (active && (!restored || changedDepartmentOrPosition)) {
                boolean firstAssignment = isFirstAssignment(tenant, employee, previousStatus);
                if (!firstAssignment) requireNonOverlappingStart(tenant, employee, now);
                jdbc.update(
                        """
INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,department_name_snapshot,position_code,position_name_snapshot,effective_from,actor_id)
SELECT e.tenant_id,e.employee_code,e.department_id,d.department_name,e.primary_position_code,p.position_name,
       CASE WHEN ? THEN COALESCE(CONVERT_TZ(DATE(CONVERT_TZ(e.entry_date,'+00:00','+08:00')),'+08:00','+00:00'),?) ELSE ? END,?
FROM hr_employee e JOIN hr_department d ON d.tenant_id=e.tenant_id AND d.id=e.department_id AND d.deleted=0 AND d.status_code='ACTIVE'
JOIN hr_position p ON p.tenant_id=e.tenant_id AND p.position_code=e.primary_position_code AND p.deleted=0 AND p.status_code='ACTIVE'
WHERE e.tenant_id=? AND e.employee_code=? AND e.deleted=0
""",
                        firstAssignment,
                        now,
                        now,
                        actor,
                        tenant,
                        employee);
            }
        }
        if (active && "ACTIVE".equals(previousStatus))
            alignFirstAssignmentStart(tenant, employee, previous.entryDate(), actor);
        change(
                tenant,
                previousStatus == null ? "EMPLOYEE_SOURCE_CREATE" : "EMPLOYEE_SOURCE_UPDATE",
                employee,
                actor);
    }

    /** 同一组织事务内同步首任起始日，后续调岗和返聘期间不参与。 */
    private void alignFirstAssignmentStart(
            String tenant, String employee, LocalDateTime previousEntry, String actor) {
        var priorDay = previousEntry == null
                ? null
                : utcBusinessDayStart(previousEntry.toInstant(ZoneOffset.UTC).atZone(BUSINESS_ZONE).toLocalDate());
        var assignment = jdbc.query(
                """
SELECT a.id,a.revision,a.effective_from,a.effective_to,
       CASE WHEN a.effective_from=? THEN %s
            ELSE %s
       END AS corrected_start
FROM hr_employee e JOIN hr_employee_assignment a
    ON a.tenant_id=e.tenant_id COLLATE utf8mb4_general_ci
   AND a.employee_code=e.employee_code COLLATE utf8mb4_general_ci
WHERE e.tenant_id=? AND e.employee_code=? AND e.deleted=0 AND e.entry_date IS NOT NULL
  AND %s
""".formatted(PAYROLL_ENTRY_DAY_START, PAYROLL_ASSIGNMENT_START_FOR_WRITE, FIRST_ASSIGNMENT),
                (rs, n) -> new FirstAssignmentStart(
                        rs.getLong("id"),
                        rs.getInt("revision"),
                        rs.getObject("effective_from", LocalDateTime.class),
                        rs.getObject("effective_to", LocalDateTime.class),
                        rs.getObject("corrected_start", LocalDateTime.class)),
                priorDay, tenant, employee);
        if (assignment.isEmpty()) return;
        var first = assignment.getFirst();
        if (first.corrected().equals(first.recorded())
                || first.end() != null && !first.corrected().isBefore(first.end())) return;
        if (jdbc.update(
                        """
UPDATE hr_employee_assignment SET effective_from=?,revision=revision+1
WHERE tenant_id=? AND employee_code=? AND id=? AND revision=?
""",
                        first.corrected(), tenant, employee, first.id(), first.revision()) != 1)
            throw new BusinessException(ErrorCode.CONFLICT, "任职记录已修改，请刷新", List.of());
        change(tenant, "EMPLOYEE_FIRST_ASSIGNMENT_DATE_REPAIR", employee, actor);
    }

    private record FirstAssignmentStart(
            long id, int revision, LocalDateTime recorded, LocalDateTime end, LocalDateTime corrected) {}

    private boolean restoreScheduledAssignment(
            String tenant, String employee, PreviousAssignment previous, LocalDateTime now) {
        if (previous == null || !"LEFT".equals(previous.status()) || previous.leaveDate() == null)
            return false;
        var expectedEnd = closingTime("LEFT", previous.leaveDate().toInstant(ZoneOffset.UTC), now);
        if (!expectedEnd.isAfter(now) || hasOpenAssignment(tenant, employee)) return false;
        var latest = jdbc.queryForList(
                """
SELECT id FROM hr_employee_assignment WHERE tenant_id=? AND employee_code=?
 ORDER BY effective_from DESC,id DESC LIMIT 1
""",
                Long.class, tenant, employee);
        if (latest.isEmpty()) return false;
        // Match the scheduled closure on the original role and department without touching older terms.
        return jdbc.update(
                        """
UPDATE hr_employee_assignment SET effective_to=NULL,revision=revision+1
 WHERE tenant_id=? AND employee_code=? AND id=? AND department_id=? AND position_code=?
   AND effective_to=?
""",
                        tenant, employee, latest.getFirst(), previous.departmentId(),
                        previous.positionCode(), expectedEnd)
                == 1;
    }

    private LocalDateTime assignmentClock() {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
    }

    private static LocalDateTime closingTime(String status, Instant leaveDate, LocalDateTime now) {
        if (!"LEFT".equals(status) || leaveDate == null) return now;
        // HR's last employed date is inclusive. Assignment periods store an exclusive end.
        return utcBusinessDayStart(leaveDate.atZone(BUSINESS_ZONE).toLocalDate().plusDays(1));
    }

    private static LocalDateTime utcBusinessDayStart(LocalDate date) {
        return LocalDateTime.ofInstant(
                date.atStartOfDay(BUSINESS_ZONE).toInstant(), ZoneOffset.UTC);
    }

    private boolean isFirstAssignment(String tenant, String employee, String previousStatus) {
        if (previousStatus == null) return true;
        if (!Set.of("ACTIVE", "PENDING").contains(previousStatus)) return false;
        return count(
                        "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND employee_code=?",
                        tenant,
                        employee)
                == 0;
    }

    private void closeAssignment(String tenant, String employee, LocalDateTime end) {
        int changed = jdbc.update(
                """
UPDATE hr_employee_assignment SET effective_to=?,revision=revision+1
 WHERE tenant_id=? AND employee_code=? AND effective_to IS NULL AND effective_from<?
""",
                end, tenant, employee, end);
        if (changed == 0 && hasOpenAssignment(tenant, employee))
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "任职结束时间必须晚于当前任职开始时间，请核对日期", List.of());
    }

    private boolean hasOpenAssignment(String tenant, String employee) {
        return count(
                        "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=?"
                                + " AND employee_code=? AND effective_to IS NULL",
                        tenant, employee) > 0;
    }

    private void requireNonOverlappingStart(String tenant, String employee, LocalDateTime start) {
        if (count(
                        "SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=?"
                                + " AND employee_code=? AND effective_to>?",
                        tenant, employee, start) > 0)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "新任职开始时间与已有任职重叠，请核对日期", List.of());
    }

    void change(String tenant, String type, String ref, String actor) {
        jdbc.update("UPDATE hr_organization_state SET version=version+1 WHERE tenant_id=?", tenant);
        jdbc.update(
                """
                INSERT INTO hr_organization_change(tenant_id,version,event_type,object_ref,actor_id)
                SELECT tenant_id,version,?,?,? FROM hr_organization_state WHERE tenant_id=?
                """,
                type,
                ref,
                actor,
                tenant);
    }

    @Override
    public List<HrDepartmentView> departments(String tenant) {
        return jdbc.query(
                """
                SELECT d.*, e.employee_name AS current_leader_name, e.mobile AS current_leader_phone
                  FROM hr_department d LEFT JOIN hr_employee e ON e.tenant_id=d.tenant_id
                   AND e.employee_code=d.leader_employee_code AND e.deleted=0
                  WHERE d.tenant_id=? AND d.deleted=0 ORDER BY d.sort_order,d.id
                """,
                (rs, n) -> department(rs),
                tenant);
    }

    @Override
    public List<HrDepartmentView> visibleDepartments(String tenant, String action) {
        if (scopes.allDepartments(action)) return departments(tenant);
        var visible = visibleDepartmentIds(tenant, action);
        return departments(tenant).stream().filter(d -> visible.contains(d.id())).toList();
    }

    private Set<Long> visibleDepartmentIds(String tenant, String action) {
        var predicate = scopes.departmentPredicate(action);
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.addAll(predicate.args());
        return new HashSet<>(jdbc.queryForList(
                "SELECT id FROM hr_department WHERE tenant_id=? AND deleted=0 AND " + predicate.sql(),
                Long.class, args.toArray()));
    }

    private void requireDepartmentChange(String tenant, HrDepartmentView old, Long parent) {
        String action = old != null ? "hr:department:update"
                : parent != null && SupplyAuthorizationContext.current().isPresent()
                        ? "hr:department:create-child" : "hr:department:create";
        if (scopes.allDepartments(action)) return;
        var visible = visibleDepartmentIds(tenant, action);
        if (old != null && !visible.contains(old.id())) throw new AuthorizationDeniedException(action);
        if (old != null && Objects.equals(old.parentId(), parent)) return;
        if (parent == null || !visible.contains(parent)) throw new AuthorizationDeniedException(action);
        // 移动节点会同时改变整棵子树的权限继承。
        if (old != null && !visible.containsAll(jdbc.queryForList(
                "SELECT descendant_id FROM hr_department_closure WHERE tenant_id=? AND ancestor_id=?",
                Long.class, tenant, old.id()))) throw new AuthorizationDeniedException(action);
    }

    private static HrDepartmentView department(ResultSet rs) throws SQLException {
        return new HrDepartmentView(
                rs.getLong("id"),
                rs.getObject("parent_id", Long.class),
                rs.getString("department_code"),
                rs.getString("department_name"),
                rs.getInt("sort_order"),
                rs.getString("status_code"),
                rs.getInt("revision"),
                rs.getString("current_leader_name"), rs.getString("current_leader_phone"),
                rs.getObject("established_date", java.time.LocalDate.class),
                rs.getTimestamp("created_time").toInstant(), rs.getString("created_by"), rs.getString("created_by_name"),
                rs.getTimestamp("updated_time").toInstant(), rs.getString("updated_by"), rs.getString("updated_by_name"), rs.getString("leader_employee_code"));
    }

    @Override
    public HrDepartmentView saveDepartment(
            String tenant, Long id, HrDepartmentCommand c, String actor) {
        String actorName = actorNames.resolve(tenant, actor);
        return tx.execute(
                status -> {
                    lock(tenant);
                    var all = new ArrayList<>(departments(tenant));
                    HrDepartmentView old =
                            id == null
                                    ? null
                                    : all.stream()
                                            .filter(d -> d.id().equals(id))
                                            .findFirst()
                                            .orElseThrow(
                                                    () -> new IllegalArgumentException("部门不存在"));
                    requireDepartmentChange(tenant, old, c.parentId());
                    if ((old == null ? 0 : old.revision()) != c.revision())
                        throw new BusinessException(ErrorCode.CONFLICT, "部门已修改，请刷新", List.of());
                    if (c.parentId() != null
                            && all.stream()
                                    .noneMatch(
                                            d ->
                                                    d.id().equals(c.parentId())
                                                            && "ACTIVE".equals(d.statusCode())))
                        throw new IllegalArgumentException("请选择当前租户有效的上级部门");
                    if (id != null && "INACTIVE".equals(c.statusCode())) {
                        if (count(
                                                "SELECT COUNT(*) FROM hr_department WHERE"
                                                    + " tenant_id=? AND parent_id=? AND"
                                                    + " status_code='ACTIVE' AND deleted=0",
                                                tenant,
                                                id)
                                        > 0
                                || count(
                                                """
SELECT COUNT(*) FROM hr_employee e JOIN hr_department_closure c
  ON c.tenant_id=e.tenant_id AND c.descendant_id=e.department_id
 WHERE e.tenant_id=? AND c.ancestor_id=? AND e.employment_status='ACTIVE' AND e.deleted=0
""",
                                                tenant,
                                                id)
                                        > 0)
                            throw new IllegalArgumentException("请先处理有效下级部门和在职员工，再停用部门");
                    }
                    String leaderName = null;
                    if (c.leaderEmployeeCode() != null) {
                        var leaders = jdbc.query("SELECT id,employee_name FROM hr_employee WHERE tenant_id=? AND employee_code=? AND deleted=0 AND employment_status='ACTIVE'",
                                (r,n) -> Map.entry(r.getLong("id"), r.getString("employee_name")), tenant, c.leaderEmployeeCode());
                        if (leaders.size()!=1) throw new IllegalArgumentException("请选择当前企业的在职员工担任部门负责人");
                        scopes.requireEmployee(tenant, leaders.getFirst().getKey(), "hr:employee:read");
                        leaderName = leaders.getFirst().getValue();
                    }
                    Long target = id;
                    if (target == null) {
                        String code =
                                "DEP"
                                        + UUID.randomUUID()
                                                .toString()
                                                .replace("-", "")
                                                .substring(0, 20)
                                                .toUpperCase(Locale.ROOT);
                        jdbc.update(
                                """
INSERT INTO hr_department(tenant_id,department_code,parent_id,department_name,sort_order,status_code,
 leader_name,leader_employee_code,established_date,created_by,created_by_name,updated_by,updated_by_name,created_time,updated_time)
VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
""",
                                tenant,
                                code,
                                c.parentId(),
                                c.departmentName(),
                                c.sortOrder(),
                                c.statusCode(), leaderName, c.leaderEmployeeCode(), c.establishedDate(),
                                actor, actorName, actor, actorName);
                        target =
                                jdbc.queryForObject(
                                        "SELECT id FROM hr_department WHERE tenant_id=? AND"
                                            + " department_code=?",
                                        Long.class,
                                        tenant,
                                        code);
                    } else {
                        jdbc.update(
                                """
UPDATE hr_department SET parent_id=?,department_name=?,sort_order=?,status_code=?,
       leader_name=?,leader_employee_code=?,established_date=?,updated_by=?,updated_by_name=?,
       revision=revision+1,updated_time=UTC_TIMESTAMP(6) WHERE tenant_id=? AND id=? AND revision=?
""",
                                c.parentId(),
                                c.departmentName(),
                                c.sortOrder(),
                                c.statusCode(), leaderName, c.leaderEmployeeCode(), c.establishedDate(), actor, actorName,
                                tenant,
                                target,
                                c.revision());
                        // 当前展示跟随更名；任职历史和已确认业务快照不更新。
                        jdbc.update(
                                """
UPDATE hr_employee SET department_name_snapshot=?,revision=revision+1,updated_time=UTC_TIMESTAMP(6),updated_by=?,updated_by_name=?
 WHERE tenant_id=? AND department_id=? AND deleted=0 AND NOT(department_name_snapshot <=> ?)
""",
                                c.departmentName(), actor, actorName,
                                tenant,
                                target,
                                c.departmentName());
                    }
                    if (old == null || !Objects.equals(old.parentId(), c.parentId())
                            || !old.departmentName().equals(c.departmentName())
                            || !old.statusCode().equals(c.statusCode())) {
                        jdbc.update("""
                            INSERT INTO hr_department_parent_history(tenant_id,department_id,effective_at,
                                parent_id,department_name,department_code,status_code)
                            SELECT tenant_id,id,updated_time,parent_id,department_name,department_code,status_code
                              FROM hr_department WHERE tenant_id=? AND id=?
                            """, tenant, target);
                    }
                    rebuild(tenant);
                    change(
                            tenant,
                            id == null ? "DEPARTMENT_CREATE" : "DEPARTMENT_UPDATE",
                            String.valueOf(target),
                            actor);
                    long resultId = target;
                    return departments(tenant).stream()
                            .filter(d -> d.id() == resultId)
                            .findFirst()
                            .orElseThrow();
                });
    }

    private void rebuild(String tenant) {
        List<DepartmentTree.Path> paths =
                DepartmentTree.closure(
                        departments(tenant).stream()
                                .map(d -> new DepartmentTree.Node(d.id(), d.parentId()))
                                .toList());
        jdbc.update("DELETE FROM hr_department_closure WHERE tenant_id=?", tenant);
        jdbc.batchUpdate(
                "INSERT INTO hr_department_closure(tenant_id,ancestor_id,descendant_id,depth)"
                    + " VALUES(?,?,?,?)",
                paths,
                200,
                (ps, p) -> {
                    ps.setString(1, tenant);
                    ps.setLong(2, p.ancestorId());
                    ps.setLong(3, p.descendantId());
                    ps.setInt(4, p.depth());
                });
    }

    @Override
    public void deleteDepartment(String tenant, long id, int revision, String actor) {
        tx.executeWithoutResult(
                status -> {
                    lock(tenant);
                    if (!scopes.allDepartments("hr:department:delete")
                            && !visibleDepartmentIds(tenant, "hr:department:delete").contains(id))
                        throw new AuthorizationDeniedException("hr:department:delete");
                    HrDepartmentView department =
                            departments(tenant).stream()
                                    .filter(d -> d.id() == id)
                                    .findFirst()
                                    .orElseThrow(() -> new IllegalArgumentException("部门不存在"));
                    if (department.revision() != revision)
                        throw new BusinessException(ErrorCode.CONFLICT, "部门已修改，请刷新", List.of());
                    if (count("SELECT COUNT(*) FROM hr_department WHERE tenant_id=? AND parent_id=?", tenant, id) > 0)
                        throw new IllegalArgumentException("此部门存在下级或历史下级记录，无法永久删除");
                    if (count("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=? AND department_id=?", tenant, id) > 0
                            || count("SELECT COUNT(*) FROM hr_employee_assignment WHERE tenant_id=? AND department_id=?", tenant, id) > 0)
                        throw new IllegalArgumentException("员工或任职历史引用了此部门。如需停止使用，请编辑并停用部门");
                    var refs = new NamedParameterJdbcTemplate(jdbc);
                    boolean referenced = Boolean.TRUE.equals(refs.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM hr_payroll WHERE tenant_id=:tenant AND department_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_expense WHERE tenant_id=:tenant AND department_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_payroll_input WHERE tenant_id=:tenant AND department_override_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_payroll_rule_department WHERE tenant_id=:tenant AND department_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_attendance_rule WHERE tenant_id=:tenant AND department_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_attendance_audit WHERE tenant_id=:tenant AND department_id=:id)
                                OR EXISTS(SELECT 1 FROM hr_attendance_note WHERE tenant_id=:tenant AND
                                    (confirmed_department_id=:id OR confirmed_rule_department_id=:id))
                                OR EXISTS(SELECT 1 FROM hr_business_target WHERE tenant_id=:tenant AND dimension_type='CITY' AND dimension_code=:code)
                                OR EXISTS(SELECT 1 FROM hr_target_completion WHERE tenant_id=:tenant AND dimension_type='CITY' AND dimension_code=:code)
                            """, Map.of("tenant", tenant, "id", id, "code", department.departmentCode()), Boolean.class));
                    if (referenced)
                        throw new IllegalArgumentException("薪酬、报销、考勤或经营目标引用了此部门。如需停止使用，请编辑并停用部门");
                    jdbc.update("DELETE FROM hr_department_closure WHERE tenant_id=? AND (ancestor_id=? OR descendant_id=?)",
                            tenant, id, id);
                    jdbc.update("""
                        INSERT INTO hr_department_parent_history(tenant_id,department_id,effective_at,
                            parent_id,department_name,department_code,status_code)
                        SELECT tenant_id,id,UTC_TIMESTAMP(6),parent_id,department_name,department_code,'DELETED'
                          FROM hr_department WHERE tenant_id=? AND id=?
                        """, tenant, id);
                    jdbc.update("DELETE FROM hr_department WHERE tenant_id=? AND id=? AND revision=?", tenant, id, revision);
                    change(tenant, "DEPARTMENT_DELETE", String.valueOf(id), actor);
                });
    }

    @Override
    public void deleteEmployee(String tenant, long id, int revision, String actor) {
        String actorName = actorNames.resolve(tenant, actor);
        tx.executeWithoutResult(status -> {
            lock(tenant);
            scopes.requireEmployee(tenant, id, "hr:employee:delete");
            var rows = jdbc.queryForList(
                    "SELECT employee_code,revision FROM hr_employee WHERE tenant_id=? AND id=? AND deleted=0 FOR UPDATE",
                    tenant, id);
            if (rows.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND, "员工不存在", List.of());
            var row = rows.getFirst();
            if (((Number) row.get("revision")).intValue() != revision)
                throw new BusinessException(ErrorCode.CONFLICT, "员工已修改，请刷新", List.of());
            String code = (String) row.get("employee_code");
            if (count("SELECT COUNT(*) FROM hr_department WHERE tenant_id=? AND leader_employee_code=? AND deleted=0", tenant, code) > 0
                    || count("SELECT COUNT(*) FROM hr_employee WHERE tenant_id=? AND leader_employee_code=? AND id<>? AND deleted=0", tenant, code, id) > 0)
                throw new BusinessException(ErrorCode.CONFLICT, "请先调整部门负责人或直属下级", List.of());
            int changed = jdbc.update("""
UPDATE hr_employee SET deleted=1,revision=revision+1,access_version=access_version+1,
 updated_by=?,updated_by_name=?,updated_time=UTC_TIMESTAMP(6)
 WHERE tenant_id=? AND id=? AND revision=? AND deleted=0
""", actor, actorName, tenant, id, revision);
            if (changed != 1) throw new BusinessException(ErrorCode.CONFLICT, "员工已修改，请刷新", List.of());
            // 保留历史任职与来源映射；来源同步看到已删除主档时不得重新创建。
            jdbc.update("""
UPDATE hr_employee_assignment SET effective_to=UTC_TIMESTAMP(6),revision=revision+1
 WHERE tenant_id=? AND employee_code=? AND effective_to IS NULL
""", tenant, code);
            change(tenant, "EMPLOYEE_DELETE", code, actor);
        });
    }

    @Override
    public long saveEmployee(String tenant, Long id, HrEmployeeCommand c, String actor) {
        String actorName = actorNames.resolve(tenant, actor);
        return Objects.requireNonNull(
                tx.execute(
                        status -> {
                            lock(tenant);
                            HrEmployeeIdentityView old = null;
                            if (id != null) {
                                List<String> code =
                                        jdbc.query(
                                                "SELECT employee_code FROM hr_employee WHERE"
                                                    + " tenant_id=? AND id=? AND deleted=0",
                                                (rs, n) -> rs.getString(1),
                                                tenant,
                                                id);
                                if (code.size() != 1) throw new IllegalArgumentException("员工不存在");
                                scopes.requireEmployee(tenant, id, "hr:employee:update");
                                old = rawIdentity(tenant, code.getFirst()).orElseThrow();
                            }
                            if ((old == null ? 0 : old.employeeRevision()) != c.revision())
                                throw new BusinessException(ErrorCode.CONFLICT, "员工已修改，请刷新", List.of());
                            LocalDateTime previousEntry = null;
                            if (old != null && "ACTIVE".equals(old.employmentStatus())
                                    && "ACTIVE".equals(c.employmentStatus())) {
                                previousEntry = jdbc.queryForObject(
                                        "SELECT entry_date FROM hr_employee WHERE tenant_id=? AND id=? AND deleted=0",
                                        LocalDateTime.class, tenant, id);
                            }
                            PreviousAssignment previous = null;
                            if (old != null && "LEFT".equals(old.employmentStatus())
                                    && "ACTIVE".equals(c.employmentStatus())) {
                                var leaveDate = jdbc.queryForObject(
                                        "SELECT leave_date FROM hr_employee WHERE tenant_id=? AND id=? AND deleted=0",
                                        LocalDateTime.class, tenant, id);
                                previous = new PreviousAssignment(
                                        old.employmentStatus(), leaveDate, old.departmentId(), old.positionCode());
                            }
                            if (old == null
                                    || !Objects.equals(old.departmentId(), c.departmentId())
                                    || !Objects.equals(old.positionCode(), c.positionCode()))
                                scopes.requireDepartment(
                                        tenant,
                                        c.departmentId(),
                                        id == null ? "hr:employee:create" : "hr:employee:update");
                            if (old != null && !old.employmentStatus().equals(c.employmentStatus()))
                                scopes.requireEmployee(tenant, id, "hr:employee:status");
                            HrDepartmentView department =
                                    departments(tenant).stream()
                                            .filter(d -> d.id().equals(c.departmentId()))
                                            .findFirst()
                                            .orElseThrow(
                                                    () -> new IllegalArgumentException("请选择有效部门"));
                            if (!"ACTIVE".equals(department.statusCode()))
                                throw new IllegalArgumentException("不能选择停用部门");
                            List<String> positionNames =
                                    jdbc.query(
                                            """
SELECT position_name FROM hr_position WHERE tenant_id=? AND position_code=?
  AND status_code='ACTIVE' AND deleted=0
""",
                                            (rs, n) -> rs.getString(1),
                                            tenant,
                                            c.positionCode());
                            if (positionNames.size() != 1)
                                throw new IllegalArgumentException("请选择有效岗位职位");
                            // 手工维护与来源同步持有同一租户锁，查重和写入必须在同一事务。
                            if (c.mobile() != null && !c.mobile().isBlank()) {
                                var duplicate = jdbc.query(
                                        "SELECT employee_code,employee_name FROM hr_employee WHERE tenant_id=? AND deleted=0 AND mobile=? AND (? IS NULL OR id<>?) LIMIT 1",
                                        (r, n) -> r.getString("employee_name") + "（" + r.getString("employee_code") + "）",
                                        tenant, c.mobile().strip(), id, id);
                                if (!duplicate.isEmpty()) throw new BusinessException(ErrorCode.CONFLICT,
                                        "手机号已属于员工" + duplicate.getFirst() + "，请使用已有档案，不要重复新增", List.of());
                            }
                            String code =
                                    old == null
                                            ? codes.generateUnique(
                                                    HrBusinessCodeRules.EMPLOYEE,
                                                    candidate ->
                                                            count(
                                                                            "SELECT COUNT(*) FROM"
                                                                                + " hr_employee"
                                                                                + " WHERE"
                                                                                + " tenant_id=? AND"
                                                                                + " employee_code=?",
                                                                            tenant,
                                                                            candidate)
                                                                    == 0)
                                            : old.employeeCode();
                            Long target = id;
                            if (target == null) {
                                jdbc.update(
                                        """
INSERT INTO hr_employee(tenant_id,employee_code,employee_name,mobile,email,employment_status,
    primary_position_code,primary_position_name_snapshot,department_id,department_name_snapshot,
    entry_date,leave_date,source_system,remark,created_by,updated_by)
VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'MANUAL',?,?,?)
""",
                                        tenant,
                                        code,
                                        c.employeeName(),
                                        c.mobile(),
                                        c.email(),
                                        c.employmentStatus(),
                                        c.positionCode(),
                                        positionNames.getFirst(),
                                        department.id(),
                                        department.departmentName(),
                                        timestamp(c.entryDate()),
                                        timestamp(c.leaveDate()),
                                        c.remark(),
                                        actor,
                                        actor);
                                target =
                                        jdbc.queryForObject(
                                                "SELECT id FROM hr_employee WHERE tenant_id=? AND"
                                                    + " employee_code=?",
                                                Long.class,
                                                tenant,
                                                code);
                            } else {
                                int changed =
                                        jdbc.update(
                                                """
UPDATE hr_employee SET access_version=access_version+CASE WHEN employment_status='ACTIVE' AND ?<>'ACTIVE' THEN 1 ELSE 0 END,
    employee_name=?,mobile=?,email=?,employment_status=?,primary_position_code=?,
    primary_position_name_snapshot=?,department_id=?,department_name_snapshot=?,entry_date=?,leave_date=?,
    remark=?,revision=revision+1,updated_by=?,updated_time=UTC_TIMESTAMP(6)
 WHERE tenant_id=? AND id=? AND revision=? AND deleted=0
""",
                                                c.employmentStatus(),
                                                c.employeeName(),
                                                c.mobile(),
                                                c.email(),
                                                c.employmentStatus(),
                                                c.positionCode(),
                                                positionNames.getFirst(),
                                                department.id(),
                                                department.departmentName(),
                                                timestamp(c.entryDate()),
                                                timestamp(c.leaveDate()),
                                                c.remark(),
                                                actor,
                                                tenant,
                                                target,
                                                c.revision());
                                if (changed != 1)
                                    throw new BusinessException(ErrorCode.CONFLICT, "员工已修改，请刷新", List.of());
                            }
                            employeeMapper.update(null,
                                    new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.rigour.hr.infrastructure.persistence.entity.HrEmployeeEntity>()
                                            .eq("tenant_id", tenant).eq("id", target).eq("deleted", 0)
                                            .set("regularized", c.regularized())
                                            .set("regularization_date", c.regularizationDate())
                                            .set("payroll_category", c.payrollCategory())
                                            .set("salary_effective_from", c.salaryEffectiveFrom()));
                            String jobGrade = c.jobGrade();
                            if ((jobGrade == null || jobGrade.isBlank()) && "业务员".equals(positionNames.getFirst())) jobGrade = "S1";
                            jdbc.update("UPDATE hr_employee SET job_grade=?, updated_by_name=?, created_by_name=CASE WHEN ? THEN ? ELSE created_by_name END WHERE tenant_id=? AND id=?",
                                    jobGrade, actorName, id == null, actorName, tenant, target);
                            if (c.profile() != null) {
                                var p = c.profile();
                                jdbc.update("""
INSERT INTO hr_employee_profile(tenant_id,employee_id,id_number,contract_end_date,education,registered_address,
 household_type,residential_address,bank_account,bank_name,social_insurance,emergency_contact,emergency_phone,
 graduation_school,major,regular_salary,probation_salary,probation_period)
VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id_number=VALUES(id_number),contract_end_date=VALUES(contract_end_date),
 education=VALUES(education),registered_address=VALUES(registered_address),household_type=VALUES(household_type),
 residential_address=VALUES(residential_address),bank_account=VALUES(bank_account),bank_name=VALUES(bank_name),
 social_insurance=VALUES(social_insurance),emergency_contact=VALUES(emergency_contact),emergency_phone=VALUES(emergency_phone),
 graduation_school=VALUES(graduation_school),major=VALUES(major),regular_salary=VALUES(regular_salary),
 probation_salary=VALUES(probation_salary),probation_period=VALUES(probation_period)
""", tenant,target,p.idNumber(),p.contractEndDate(),p.education(),p.registeredAddress(),p.householdType(),
                                    p.residentialAddress(),p.bankAccount(),p.bankName(),p.socialInsurance(),p.emergencyContact(),p.emergencyPhone(),
                                    p.graduationSchool(),p.major(),p.regularSalary(),p.probationSalary(),p.probationPeriod());
                            }
                            boolean changedDepartmentOrPosition =
                                    old == null
                                            || !Objects.equals(old.departmentId(), department.id())
                                            || !Objects.equals(old.positionCode(), c.positionCode());
                            boolean changedAssignment =
                                    changedDepartmentOrPosition
                                            || !old.employmentStatus().equals(c.employmentStatus())
                                            || !hasOpenAssignment(tenant, code);
                            if (changedAssignment) {
                                var now = assignmentClock();
                                boolean restored = restoreScheduledAssignment(tenant, code, previous, now);
                                if (old != null && (!restored || changedDepartmentOrPosition))
                                    closeAssignment(
                                            tenant, code, closingTime(c.employmentStatus(), c.leaveDate(), now));
                                if ("ACTIVE".equals(c.employmentStatus())
                                        && (!restored || changedDepartmentOrPosition)) {
                                    boolean firstAssignment = isFirstAssignment(
                                            tenant, code, old == null ? null : old.employmentStatus());
                                    var from = firstAssignment && c.entryDate() != null
                                            ? utcBusinessDayStart(c.entryDate().atZone(BUSINESS_ZONE).toLocalDate())
                                            : now;
                                    if (!firstAssignment) requireNonOverlappingStart(tenant, code, from);
                                    jdbc.update(
                                            """
INSERT INTO hr_employee_assignment(tenant_id,employee_code,department_id,department_name_snapshot,
    position_code,position_name_snapshot,effective_from,actor_id) VALUES(?,?,?,?,?,?,?,?)
""",
                                            tenant,
                                            code,
                                            department.id(),
                                            department.departmentName(),
                                            c.positionCode(),
                                            positionNames.getFirst(),
                                            from,
                                            actor);
                                }
                            }
                            if (old != null && "ACTIVE".equals(old.employmentStatus())
                                    && "ACTIVE".equals(c.employmentStatus()))
                                alignFirstAssignmentStart(tenant, code, previousEntry, actor);
                            change(
                                    tenant,
                                    id == null ? "EMPLOYEE_CREATE" : "EMPLOYEE_UPDATE",
                                    code,
                                    actor);
                            return target;
                        }));
    }

    @Override
    public Optional<HrEmployeeIdentityView> identity(String tenant, String code) {
        if (!scopes.canReadCode(tenant, code)) return Optional.empty();
        return rawIdentity(tenant, code);
    }

    private Optional<HrEmployeeIdentityView> rawIdentity(String tenant, String code) {
        var rows =
                jdbc.query(
                        """
SELECT e.id,e.employee_code,e.employee_name,e.employment_status,e.department_id,e.primary_position_code,
       e.revision,e.access_version,e.entry_date,e.leave_date,d.department_name,d.status_code department_status,d.deleted department_deleted,
       p.position_name,p.status_code position_status,p.deleted position_deleted,
       COALESCE(s.version,0) organization_version,c.ancestor_id,managed.id managed_department_id
  FROM hr_employee e LEFT JOIN hr_department d ON d.tenant_id=e.tenant_id AND d.id=e.department_id
  LEFT JOIN hr_position p ON p.tenant_id=e.tenant_id AND p.position_code=e.primary_position_code
  LEFT JOIN hr_organization_state s ON s.tenant_id=e.tenant_id
  LEFT JOIN hr_department_closure c ON c.tenant_id=e.tenant_id AND c.descendant_id=e.department_id
  LEFT JOIN hr_department managed ON managed.tenant_id=e.tenant_id
       AND managed.leader_employee_code=e.employee_code AND managed.deleted=0 AND managed.status_code='ACTIVE'
       AND NOT EXISTS (
           SELECT 1 FROM hr_department_closure tree
           JOIN hr_department parent ON parent.tenant_id=tree.tenant_id AND parent.id=tree.ancestor_id
           WHERE tree.tenant_id=managed.tenant_id AND tree.descendant_id=managed.id AND tree.depth>0
                 AND parent.leader_employee_code=e.employee_code AND parent.deleted=0 AND parent.status_code='ACTIVE'
       )
 WHERE e.tenant_id=? AND e.employee_code=? AND e.deleted=0
 ORDER BY c.depth DESC
""",
                        (rs, n) -> {
                            Long departmentId = rs.getObject("department_id", Long.class);
                            Long ancestorId = rs.getObject("ancestor_id", Long.class);
                            List<Long> ancestors = ancestorId == null ? List.of() : List.of(ancestorId);
                            Long managedDepartmentId = rs.getObject("managed_department_id", Long.class);
                            String reason = null;
                            Instant now = Instant.now();
                            if (!"ACTIVE".equals(rs.getString("employment_status")))
                                reason = "员工不在有效在职状态";
                            else if (rs.getTimestamp("entry_date") != null
                                    && rs.getTimestamp("entry_date").toInstant().isAfter(now))
                                reason = "员工尚未到入职时间";
                            else if (rs.getTimestamp("leave_date") != null
                                    && !rs.getTimestamp("leave_date").toInstant().isAfter(now))
                                reason = "员工在职状态与离职日期需要核对";
                            else if (departmentId == null
                                    || !"ACTIVE".equals(rs.getString("department_status"))
                                    || rs.getInt("department_deleted") != 0
                                    || ancestors.isEmpty()) reason = "员工尚未关联有效部门";
                            else if (!"ACTIVE".equals(rs.getString("position_status"))
                                    || rs.getInt("position_deleted") != 0) reason = "员工尚未关联有效岗位";
                            return new HrEmployeeIdentityView(
                                    rs.getLong("id"),
                                    rs.getString("employee_code"),
                                    rs.getString("employee_name"),
                                    rs.getString("employment_status"),
                                    departmentId,
                                    rs.getString("department_name"),
                                    rs.getString("primary_position_code"),
                                    rs.getString("position_name"),
                                    ancestors,
                                    rs.getInt("revision"),
                                    rs.getLong("organization_version"),
                                    rs.getLong("access_version"),
                                    reason == null,
                                    reason,
                                    managedDepartmentId == null ? List.of() : List.of(managedDepartmentId));
                        },
                        tenant,
                        code);
        // 员工与部门路径在一次查询内读取；RowMapper 中再次借连接会耗尽小连接池。
        return rows.stream().findFirst().map(first -> new HrEmployeeIdentityView(
                first.id(), first.employeeCode(), first.employeeName(), first.employmentStatus(),
                first.departmentId(), first.departmentName(), first.positionCode(), first.positionName(),
                rows.stream().flatMap(row -> row.departmentAncestorIds().stream()).distinct().toList(),
                first.employeeRevision(), first.organizationVersion(), first.accessVersion(),
                first.usable(), first.unavailableReason(), first.usable()
                        ? rows.stream().flatMap(row -> row.managedDepartmentIds().stream()).distinct().sorted().toList()
                        : List.of()));
    }

    @Override
    public HrPageView<HrEmployeeIdentityView> identities(
            String tenant, String keyword, int begin, int step) {
        String key = keyword == null ? null : keyword.strip();
        var scope = scopes.employeePredicate("hr:employee:read", "");
        String where =
                " WHERE tenant_id=? AND deleted=0 AND (? IS NULL OR employee_code LIKE ? OR"
                    + " employee_name LIKE ?) AND "
                        + scope.sql();
        List<Object> argsList = new ArrayList<>();
        argsList.add(tenant);
        argsList.add(key);
        argsList.add("%" + key + "%");
        argsList.add("%" + key + "%");
        argsList.addAll(scope.args());
        Object[] args = argsList.toArray();
        Long total =
                jdbc.queryForObject("SELECT COUNT(*) FROM hr_employee" + where, Long.class, args);
        var parameters = new ArrayList<>(Arrays.asList(args));
        parameters.add(step);
        parameters.add(begin);
        List<String> codes =
                jdbc.query(
                        "SELECT employee_code FROM hr_employee"
                                + where
                                + " ORDER BY employee_code LIMIT ? OFFSET ?",
                        (rs, n) -> rs.getString(1),
                        parameters.toArray());
        return new HrPageView<>(
                total == null ? 0 : total,
                begin,
                step,
                codes.stream().map(c -> identity(tenant, c).orElseThrow()).toList());
    }

    @Override
    public List<String> departmentMembers(String tenant, List<Long> ids, boolean descendants) {
        String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.addAll(ids);
        String department = descendants
                ? "EXISTS(SELECT 1 FROM hr_department_closure dc WHERE dc.tenant_id=e.tenant_id AND dc.descendant_id=e.department_id AND dc.ancestor_id IN (" + marks + "))"
                : "e.department_id IN (" + marks + ")";
        List<String> result = jdbc.queryForList("SELECT e.employee_code FROM hr_employee e JOIN hr_department d ON d.tenant_id=e.tenant_id AND d.id=e.department_id WHERE e.tenant_id=? AND e.deleted=0 AND d.deleted=0 AND d.status_code='ACTIVE' AND " + department + " ORDER BY e.employee_code LIMIT 10001", String.class, args.toArray());
        if (result.size() > 10000) throw new IllegalStateException("部门人员范围超过单次授权查询上限");
        return result;
    }

    @Override
    public List<HrAssignmentView> assignments(String tenant, long employeeId) {
        scopes.requireEmployee(tenant, employeeId, "hr:employee:read");
        return jdbc.query(
                """
SELECT a.*, """ + PAYROLL_ASSIGNMENT_START + """
 AS payroll_effective_from
FROM hr_employee_assignment a JOIN hr_employee e
  ON e.tenant_id=a.tenant_id AND e.employee_code=a.employee_code
 WHERE e.tenant_id=? AND e.id=? AND e.deleted=0 ORDER BY a.effective_from DESC,a.id DESC
""",
                (rs, n) ->
                        new HrAssignmentView(
                                rs.getLong("id"),
                                rs.getLong("department_id"),
                                rs.getString("department_name_snapshot"),
                                rs.getString("position_code"),
                                rs.getString("position_name_snapshot"),
                                rs.getTimestamp("effective_from").toInstant(),
                                rs.getTimestamp("effective_to") == null
                                        ? null
                                        : rs.getTimestamp("effective_to").toInstant(),
                                rs.getTimestamp("payroll_effective_from").toInstant()),
                tenant,
                employeeId);
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private int count(String sql, Object... args) {
        return Optional.ofNullable(jdbc.queryForObject(sql, Integer.class, args)).orElse(0);
    }

    @Override
    public List<HrEmployeeLabel> employeeLabels(String tenant, List<String> codes) {
        if (codes.isEmpty()) return List.of();
        return new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT employee_code, employee_name, employment_status
                  FROM hr_employee
                 WHERE tenant_id=:tenant AND deleted=0 AND employee_code IN (:codes)
                """, java.util.Map.of("tenant", tenant, "codes", codes),
                (rs, i) -> new HrEmployeeLabel(rs.getString(1), rs.getString(2), rs.getString(3)));
    }

    @Override
    public List<Long> departed(String tenant, List<Long> ids) {
        var args = new java.util.ArrayList<Object>();
        args.add(tenant);
        args.addAll(ids);
        return jdbc.queryForList("""
                SELECT id FROM hr_employee WHERE tenant_id=? AND deleted=0
                  AND employment_status='LEFT' AND leave_date<=UTC_TIMESTAMP(6) AND id IN (%s)
                """.formatted(String.join(",", java.util.Collections.nCopies(ids.size(), "?"))),
                Long.class, args.toArray());
    }
}
