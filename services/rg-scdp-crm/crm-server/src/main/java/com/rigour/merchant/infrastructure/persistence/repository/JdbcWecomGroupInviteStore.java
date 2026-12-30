package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.WecomGroupInvite.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

/** 企微一键拉群任务持久化仓储。 */
@Repository
public class JdbcWecomGroupInviteStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;

    public JdbcWecomGroupInviteStore(JdbcTemplate db) {
        this.db = db;
        this.sql = new NamedParameterJdbcTemplate(db);
    }

    public record DirectoryMember(
            String key,
            String employeeId,
            String employeeCode,
            String userid,
            String name,
            String departmentId,
            String departmentName,
            boolean enabled,
            boolean primary) {}

    public record DirectoryInfo(long generation, String company, List<DirectoryMember> members) {}

    public record CustomerRelationRow(
            long identityId,
            String externalUserid,
            String customerName,
            String displayId,
            String avatarUrl,
            String employeeKey,
            long addedAtMs) {}

    public record InviteRecord(
            long id,
            String tenantId,
            String launchToken,
            String groupName,
            String salesEmployeeId,
            String salesUserid,
            String salesName,
            String salesDepartmentName,
            String creatorUserId,
            String creatorName,
            String creatorUserid,
            List<String> memberUserids,
            List<String> memberNames,
            List<String> externalUserids,
            List<CustomerSummary> customers,
            int customerCount,
            String status,
            int notifyErrcode,
            String notifyErrmsg,
            String chatId,
            long createdAtMs,
            Long completedAtMs) {}

    public DirectoryInfo directoryInfo(String tenantId) {
        Head h = WecomDirectory.head(db, tenantId, false);
        if (h == null) return null;
        var members = Arrays.stream(h.accounts())
                .map(a -> new DirectoryMember(
                        a.key(), a.employee(), a.code(), a.uid(), a.name(),
                        a.department(), a.team(), a.enabled(), !Boolean.FALSE.equals(a.primary())))
                .toList();
        return new DirectoryInfo(h.generation(), h.company(), members);
    }

    public List<CustomerRelationRow> findActiveRelations(
            String tenantId, String company, List<Long> identityIds, Collection<String> allowedEmployeeKeys) {
        if (identityIds == null || identityIds.isEmpty() || allowedEmployeeKeys == null || allowedEmployeeKeys.isEmpty()) {
            return List.of();
        }
        String scope = JdbcWecomDeltaStore.hash("directory/" + company);
        var params = Map.<String, Object>of(
                "tenant", tenantId,
                "source", scope,
                "ids", identityIds,
                "allowed", allowedEmployeeKeys);
        return sql.query("""
                SELECT r.identity_id, i.external_userid, i.display_name, i.avatar_url, r.employee_id, r.added_at
                FROM crm_wecom_relation r
                JOIN crm_wecom_identity i ON i.tenant_id = r.tenant_id AND i.id = r.identity_id
                WHERE r.tenant_id = :tenant AND r.scope_key = :source
                  AND r.active = 1 AND r.source_type IN ('DIRECTORY_SALES', 'DIRECTORY_OTHER')
                  AND r.identity_id IN (:ids)
                  AND r.employee_id IN (:allowed)
                ORDER BY r.added_at DESC, r.identity_id DESC
                """, params, (rs, idx) -> {
            String ext = rs.getString(2);
            String displayId = "••••" + ext.substring(Math.max(0, ext.length() - 4));
            return new CustomerRelationRow(
                    rs.getLong(1), ext, rs.getString(3), displayId, rs.getString(4),
                    rs.getString(5), rs.getTimestamp(6).getTime());
        });
    }

    public record IdentityRow(long identityId, String externalUserid, String customerName, String displayId, String avatarUrl) {}

    public List<IdentityRow> findIdentitiesByIds(String tenantId, String company, List<Long> identityIds) {
        if (identityIds == null || identityIds.isEmpty()) return List.of();
        var params = Map.<String, Object>of("tenant", tenantId, "company", company, "ids", identityIds);
        return sql.query("""
                SELECT id, external_userid, display_name, avatar_url
                FROM crm_wecom_identity
                WHERE tenant_id = :tenant AND identity_scope = :company AND id IN (:ids)
                ORDER BY id DESC
                """, params, (rs, idx) -> {
            String ext = rs.getString(2);
            String displayId = "••••" + ext.substring(Math.max(0, ext.length() - 4));
            return new IdentityRow(rs.getLong(1), ext, rs.getString(3), displayId, rs.getString(4));
        });
    }

    @Transactional
    public void insertInvite(InviteRecord rec) {
        db.update("""
                INSERT INTO crm_wecom_group_invite(
                    id, tenant_id, launch_token, group_name,
                    sales_employee_id, sales_userid, sales_name, sales_department_name,
                    creator_user_id, creator_name, creator_userid,
                    member_userids_json, member_names_json, external_userids_json, customer_summaries_json,
                    customer_count, status, notify_errcode, notify_errmsg, chat_id, created_at, completed_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rec.id(), rec.tenantId(), rec.launchToken(), rec.groupName(),
                rec.salesEmployeeId(), rec.salesUserid(), rec.salesName(), rec.salesDepartmentName(),
                rec.creatorUserId(), rec.creatorName(), rec.creatorUserid(),
                JSON.writeValueAsString(rec.memberUserids()),
                JSON.writeValueAsString(rec.memberNames()),
                JSON.writeValueAsString(rec.externalUserids()),
                JSON.writeValueAsString(rec.customers()),
                rec.customerCount(), rec.status(), rec.notifyErrcode(), rec.notifyErrmsg(), rec.chatId(),
                Timestamp.from(Instant.ofEpochMilli(rec.createdAtMs())),
                rec.completedAtMs() == null ? null : Timestamp.from(Instant.ofEpochMilli(rec.completedAtMs())));
    }

    public List<InviteRecord> listInvites(String tenantId, int limit) {
        return db.query("""
                SELECT id, tenant_id, launch_token, group_name,
                       sales_employee_id, sales_userid, sales_name, sales_department_name,
                       creator_user_id, creator_name, creator_userid,
                       member_userids_json, member_names_json, external_userids_json, customer_summaries_json,
                       customer_count, status, notify_errcode, notify_errmsg, chat_id, created_at, completed_at
                FROM crm_wecom_group_invite
                WHERE tenant_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """, (rs, idx) -> mapRow(rs), tenantId, limit);
    }

    public InviteRecord findByToken(String tenantId, String token) {
        return db.query("""
                SELECT id, tenant_id, launch_token, group_name,
                       sales_employee_id, sales_userid, sales_name, sales_department_name,
                       creator_user_id, creator_name, creator_userid,
                       member_userids_json, member_names_json, external_userids_json, customer_summaries_json,
                       customer_count, status, notify_errcode, notify_errmsg, chat_id, created_at, completed_at
                FROM crm_wecom_group_invite
                WHERE tenant_id = ? AND launch_token = ?
                """, (rs, idx) -> mapRow(rs), tenantId, token).stream().findFirst().orElse(null);
    }

    public InviteRecord findByTokenGlobal(String token) {
        return db.query("""
                SELECT id, tenant_id, launch_token, group_name,
                       sales_employee_id, sales_userid, sales_name, sales_department_name,
                       creator_user_id, creator_name, creator_userid,
                       member_userids_json, member_names_json, external_userids_json, customer_summaries_json,
                       customer_count, status, notify_errcode, notify_errmsg, chat_id, created_at, completed_at
                FROM crm_wecom_group_invite
                WHERE launch_token = ?
                """, (rs, idx) -> mapRow(rs), token).stream().findFirst().orElse(null);
    }

    @Transactional
    public void markCompleted(String tenantId, String token, String chatId, long completedAtMs) {
        db.update("""
                UPDATE crm_wecom_group_invite
                SET status = 'CREATED', chat_id = ?, completed_at = COALESCE(completed_at, ?)
                WHERE tenant_id = ? AND launch_token = ?
                """, chatId, Timestamp.from(Instant.ofEpochMilli(completedAtMs)), tenantId, token);
    }

    private static InviteRecord mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp completedTs = rs.getTimestamp(22);
        return new InviteRecord(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getString(11),
                JSON.readValue(rs.getString(12), new TypeReference<List<String>>() {}),
                JSON.readValue(rs.getString(13), new TypeReference<List<String>>() {}),
                JSON.readValue(rs.getString(14), new TypeReference<List<String>>() {}),
                JSON.readValue(rs.getString(15), new TypeReference<List<CustomerSummary>>() {}),
                rs.getInt(16),
                rs.getString(17),
                rs.getInt(18),
                rs.getString(19),
                rs.getString(20),
                rs.getTimestamp(21).getTime(),
                completedTs == null ? null : completedTs.getTime());
    }
}
