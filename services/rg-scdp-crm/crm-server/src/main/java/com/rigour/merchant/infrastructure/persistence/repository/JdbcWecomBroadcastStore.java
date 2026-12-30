package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.WecomBroadcast.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 企微批量私发消息与送达/删除状态回写仓储。 */
@Repository
public class JdbcWecomBroadcastStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;

    public JdbcWecomBroadcastStore(JdbcTemplate db) {
        this.db = db;
        this.sql = new NamedParameterJdbcTemplate(db);
    }

    public record SalesAccount(
            String key,
            String employeeId,
            String employeeCode,
            String userid,
            String name,
            String departmentId,
            String departmentName,
            boolean enabled,
            boolean primary) {}

    public record DirectoryHead(long generation, String company, List<SalesAccount> accounts) {}

    public record TargetRelation(
            long identityId,
            String externalUserid,
            String customerName,
            String displayId,
            String avatarUrl,
            String employeeKey,
            long addedAtMs) {}

    public record TaskInsert(
            long id,
            long batchId,
            String senderEmployeeId,
            String senderUserid,
            String senderName,
            String senderDepartmentName,
            String msgid,
            int customerCount,
            int submitErrcode,
            String submitErrmsg,
            String sendStatus,
            long createdAtMs) {}

    public record RecipientInsert(
            long id,
            long batchId,
            long taskId,
            long identityId,
            String externalUserid,
            String customerName,
            String displayId,
            String senderUserid,
            String deliveryStatus) {}

    public record SyncTaskRow(
            long taskId,
            String senderEmployeeId,
            String senderUserid,
            String msgid,
            String sendStatus,
            int remindCount,
            Long lastRemindedAtMs) {}

    public record RecipientLookup(long id, long identityId, String externalUserid, String deliveryStatus) {}

    public DirectoryHead directoryHead(String tenantId) {
        Head h = WecomDirectory.head(db, tenantId, false);
        if (h == null) return null;
        var accounts = Arrays.stream(h.accounts())
                .map(a -> new SalesAccount(
                        a.key(), a.employee(), a.code(), a.uid(), a.name(),
                        a.department(), a.team(), a.enabled(), !Boolean.FALSE.equals(a.primary())))
                .toList();
        return new DirectoryHead(h.generation(), h.company(), accounts);
    }

    public List<TargetRelation> findSalesTargets(
            String tenantId,
            String company,
            Collection<String> allowedEmployeeKeys,
            List<Long> identityIds,
            String keyword,
            String addedFrom,
            String addedTo,
            int maxRows) {
        if (allowedEmployeeKeys == null || allowedEmployeeKeys.isEmpty()) return List.of();
        String scope = JdbcWecomDeltaStore.hash("directory/" + company);
        var params = new HashMap<String, Object>();
        params.put("tenant", tenantId);
        params.put("source", scope);
        params.put("allowed", allowedEmployeeKeys);
        StringBuilder sb = new StringBuilder("""
                SELECT r.identity_id, i.external_userid, i.display_name, i.avatar_url, r.employee_id, r.added_at
                FROM crm_wecom_relation r
                JOIN crm_wecom_identity i ON i.tenant_id = r.tenant_id AND i.id = r.identity_id
                WHERE r.tenant_id = :tenant AND r.scope_key = :source
                  AND r.active = 1 AND r.source_type IN ('DIRECTORY_SALES', 'DIRECTORY_OTHER')
                  AND r.employee_id IN (:allowed)
                """);
        if (identityIds != null && !identityIds.isEmpty()) {
            sb.append(" AND r.identity_id IN (:ids) ");
            params.put("ids", identityIds);
        }
        if (keyword != null && !keyword.isBlank()) {
            sb.append(" AND LOCATE(:kw, i.display_name) > 0 ");
            params.put("kw", keyword.strip());
        }
        if (addedFrom != null && !addedFrom.isBlank()) {
            sb.append(" AND r.added_at >= :start ");
            params.put("start", Timestamp.from(LocalDate.parse(addedFrom).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant()));
        }
        if (addedTo != null && !addedTo.isBlank()) {
            sb.append(" AND r.added_at < :end ");
            params.put("end", Timestamp.from(LocalDate.parse(addedTo).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant()));
        }
        sb.append(" ORDER BY r.added_at DESC, r.identity_id DESC LIMIT ").append(maxRows);
        return sql.query(sb.toString(), params, (rs, i) -> {
            String ext = rs.getString(2);
            String displayId = "••••" + ext.substring(Math.max(0, ext.length() - 4));
            return new TargetRelation(
                    rs.getLong(1),
                    ext,
                    rs.getString(3),
                    displayId,
                    rs.getString(4),
                    rs.getString(5),
                    rs.getTimestamp(6).getTime());
        });
    }

    @Transactional
    public void saveBatch(
            long batchId,
            String tenantId,
            String title,
            String textContent,
            String imageMediaId,
            String imageFilename,
            String linkTitle,
            String linkDesc,
            String linkUrl,
            String linkPicUrl,
            String targetMode,
            int totalCustomers,
            int totalSenders,
            int acceptedSenders,
            int failedSenders,
            String operatorUserId,
            String operatorName,
            long createdAtMs,
            List<TaskInsert> tasks,
            List<RecipientInsert> recipients) {
        db.update("""
                INSERT INTO crm_wecom_broadcast_batch(
                    id, tenant_id, title, text_content, image_media_id, image_filename,
                    link_title, link_desc, link_url, link_pic_url, target_mode,
                    total_customers, total_senders, accepted_senders, failed_senders,
                    operator_user_id, operator_name, created_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                batchId, tenantId, title, textContent, imageMediaId, imageFilename,
                linkTitle, linkDesc, linkUrl, linkPicUrl, targetMode,
                totalCustomers, totalSenders, acceptedSenders, failedSenders,
                operatorUserId, operatorName, Timestamp.from(Instant.ofEpochMilli(createdAtMs)));

        var taskArgs = new ArrayList<Object[]>(tasks.size());
        for (var t : tasks) {
            taskArgs.add(new Object[]{
                    t.id(), tenantId, t.batchId(), t.senderEmployeeId(), t.senderUserid(),
                    t.senderName(), t.senderDepartmentName(), t.msgid(), t.customerCount(),
                    t.submitErrcode(), t.submitErrmsg(), t.sendStatus(),
                    Timestamp.from(Instant.ofEpochMilli(t.createdAtMs()))
            });
        }
        for (int s = 0; s < taskArgs.size(); s += 300) {
            db.batchUpdate("""
                    INSERT INTO crm_wecom_broadcast_task(
                        id, tenant_id, batch_id, sender_employee_id, sender_userid,
                        sender_name, sender_department_name, msgid, customer_count,
                        submit_errcode, submit_errmsg, send_status, created_at)
                    VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, taskArgs.subList(s, Math.min(s + 300, taskArgs.size())));
        }

        var recArgs = new ArrayList<Object[]>(recipients.size());
        for (var r : recipients) {
            recArgs.add(new Object[]{
                    r.id(), tenantId, r.batchId(), r.taskId(), r.identityId(),
                    r.externalUserid(), r.customerName(), r.displayId(),
                    r.senderUserid(), r.deliveryStatus()
            });
        }
        for (int s = 0; s < recArgs.size(); s += 300) {
            db.batchUpdate("""
                    INSERT INTO crm_wecom_broadcast_recipient(
                        id, tenant_id, batch_id, task_id, identity_id, external_userid,
                        customer_name, display_id, sender_userid, delivery_status)
                    VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, recArgs.subList(s, Math.min(s + 300, recArgs.size())));
        }
    }

    public List<BatchView> listBatches(String tenantId, int limit) {
        return db.query("""
                SELECT b.id, b.title, b.text_content, b.image_media_id, b.image_filename,
                       b.link_title, b.link_desc, b.link_url, b.link_pic_url, b.target_mode,
                       b.total_customers, b.total_senders, b.accepted_senders, b.failed_senders,
                       b.operator_name, b.created_at,
                       COALESCE(SUM(CASE WHEN t.send_status = 'SENT' THEN 1 ELSE 0 END), 0) AS sent_senders,
                       COALESCE(SUM(t.delivered_count), 0) AS delivered_cnt,
                       COALESCE(SUM(t.undelivered_count), 0) AS undelivered_cnt,
                       COALESCE(SUM(t.deleted_count), 0) AS deleted_cnt,
                       COALESCE(SUM(t.limit_count), 0) AS limit_cnt
                FROM crm_wecom_broadcast_batch b
                LEFT JOIN crm_wecom_broadcast_task t ON t.tenant_id = b.tenant_id AND t.batch_id = b.id
                WHERE b.tenant_id = ?
                GROUP BY b.id
                ORDER BY b.created_at DESC, b.id DESC
                LIMIT ?
                """, (rs, idx) -> new BatchView(
                Long.toString(rs.getLong(1)),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getInt(11),
                rs.getInt(12),
                rs.getInt(13),
                rs.getInt(14),
                rs.getInt(17),
                rs.getInt(18),
                rs.getInt(19),
                rs.getInt(20),
                rs.getInt(21),
                0,
                rs.getString(15),
                rs.getTimestamp(16).getTime(),
                List.of(),
                List.of()), tenantId, limit);
    }

    public BatchView findBatch(String tenantId, long batchId, int newlyDetectedDeleted) {
        var header = db.query("""
                SELECT id, title, text_content, image_media_id, image_filename,
                       link_title, link_desc, link_url, link_pic_url, target_mode,
                       total_customers, total_senders, accepted_senders, failed_senders,
                       operator_name, created_at
                FROM crm_wecom_broadcast_batch
                WHERE tenant_id = ? AND id = ?
                """, (rs, idx) -> new Object[]{
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10),
                rs.getInt(11), rs.getInt(12), rs.getInt(13), rs.getInt(14),
                rs.getString(15), rs.getTimestamp(16).getTime()
        }, tenantId, batchId).stream().findFirst().orElse(null);
        if (header == null) return null;

        var tasks = db.query("""
                SELECT id, sender_employee_id, sender_userid, sender_name, sender_department_name,
                       msgid, customer_count, submit_errcode, submit_errmsg, send_status,
                       sent_time, delivered_count, undelivered_count, deleted_count, limit_count,
                       remind_count, last_reminded_at, last_synced_at
                FROM crm_wecom_broadcast_task
                WHERE tenant_id = ? AND batch_id = ?
                ORDER BY id ASC
                """, (rs, idx) -> {
            Timestamp sentTs = rs.getTimestamp(11);
            Timestamp remindTs = rs.getTimestamp(17);
            Timestamp syncTs = rs.getTimestamp(18);
            return new TaskView(
                    Long.toString(rs.getLong(1)),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getInt(7),
                    rs.getInt(8),
                    rs.getString(9),
                    rs.getString(10),
                    sentTs == null ? null : sentTs.getTime(),
                    rs.getInt(12),
                    rs.getInt(13),
                    rs.getInt(14),
                    rs.getInt(15),
                    rs.getInt(16),
                    remindTs == null ? null : remindTs.getTime(),
                    syncTs == null ? null : syncTs.getTime());
        }, tenantId, batchId);

        var deletedRecipients = db.query("""
                SELECT id, identity_id, customer_name, display_id, sender_userid,
                       delivery_status, send_time, last_synced_at
                FROM crm_wecom_broadcast_recipient
                WHERE tenant_id = ? AND batch_id = ? AND delivery_status = 'NOT_FRIEND'
                ORDER BY id ASC
                LIMIT 200
                """, (rs, idx) -> {
            Timestamp sendTs = rs.getTimestamp(7);
            Timestamp syncTs = rs.getTimestamp(8);
            return new RecipientView(
                    Long.toString(rs.getLong(1)),
                    Long.toString(rs.getLong(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    sendTs == null ? null : sendTs.getTime(),
                    syncTs == null ? null : syncTs.getTime());
        }, tenantId, batchId);

        int sentSenders = 0, delivered = 0, undelivered = 0, deleted = 0, limited = 0;
        for (var t : tasks) {
            if ("SENT".equals(t.sendStatus())) sentSenders++;
            delivered += t.deliveredCount();
            undelivered += t.undeliveredCount();
            deleted += t.deletedCount();
            limited += t.limitCount();
        }
        return new BatchView(
                Long.toString((Long) header[0]),
                (String) header[1],
                (String) header[2],
                (String) header[3],
                (String) header[4],
                (String) header[5],
                (String) header[6],
                (String) header[7],
                (String) header[8],
                (String) header[9],
                (Integer) header[10],
                (Integer) header[11],
                (Integer) header[12],
                (Integer) header[13],
                sentSenders,
                delivered,
                undelivered,
                deleted,
                limited,
                newlyDetectedDeleted,
                (String) header[14],
                (Long) header[15],
                tasks,
                deletedRecipients);
    }

    public List<SyncTaskRow> findSyncableTasks(String tenantId, long batchId) {
        return db.query("""
                SELECT id, sender_employee_id, sender_userid, msgid, send_status, remind_count, last_reminded_at
                FROM crm_wecom_broadcast_task
                WHERE tenant_id = ? AND batch_id = ? AND submit_errcode = 0 AND msgid IS NOT NULL
                ORDER BY id ASC
                """, (rs, idx) -> {
            Timestamp remindTs = rs.getTimestamp(7);
            return new SyncTaskRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getInt(6),
                    remindTs == null ? null : remindTs.getTime());
        }, tenantId, batchId);
    }

    public SyncTaskRow findTask(String tenantId, long batchId, long taskId) {
        return db.query("""
                SELECT id, sender_employee_id, sender_userid, msgid, send_status, remind_count, last_reminded_at
                FROM crm_wecom_broadcast_task
                WHERE tenant_id = ? AND batch_id = ? AND id = ?
                """, (rs, idx) -> {
            Timestamp remindTs = rs.getTimestamp(7);
            return new SyncTaskRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getInt(6),
                    remindTs == null ? null : remindTs.getTime());
        }, tenantId, batchId, taskId).stream().findFirst().orElse(null);
    }

    public Map<String, RecipientLookup> recipientsByExternalId(String tenantId, long taskId) {
        var map = new HashMap<String, RecipientLookup>();
        db.query("""
                SELECT id, identity_id, external_userid, delivery_status
                FROM crm_wecom_broadcast_recipient
                WHERE tenant_id = ? AND task_id = ?
                """, rs -> {
            map.put(rs.getString(3), new RecipientLookup(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)));
        }, tenantId, taskId);
        return map;
    }

    @Transactional
    public int updateTaskSyncResult(
            String tenantId,
            String company,
            long taskId,
            String sendStatus,
            Long sentTimeMs,
            int deliveredCount,
            int undeliveredCount,
            int deletedCount,
            int limitCount,
            long syncedAtMs,
            List<Object[]> recipientUpdates,
            List<Long> deletedIdentityIds,
            String senderEmployeeKey) {
        Timestamp syncedTs = Timestamp.from(Instant.ofEpochMilli(syncedAtMs));
        db.update("""
                UPDATE crm_wecom_broadcast_task
                SET send_status = ?, sent_time = COALESCE(?, sent_time),
                    delivered_count = ?, undelivered_count = ?, deleted_count = ?, limit_count = ?,
                    last_synced_at = ?
                WHERE tenant_id = ? AND id = ?
                """,
                sendStatus,
                sentTimeMs == null ? null : Timestamp.from(Instant.ofEpochMilli(sentTimeMs)),
                deliveredCount, undeliveredCount, deletedCount, limitCount,
                syncedTs, tenantId, taskId);

        if (!recipientUpdates.isEmpty()) {
            for (int s = 0; s < recipientUpdates.size(); s += 300) {
                db.batchUpdate("""
                        UPDATE crm_wecom_broadcast_recipient
                        SET delivery_status = ?, send_time = COALESCE(?, send_time), last_synced_at = ?
                        WHERE tenant_id = ? AND id = ?
                        """, recipientUpdates.subList(s, Math.min(s + 300, recipientUpdates.size())));
            }
        }

        // 将企微确认的非好友（status=2）自动同步标记至 crm_wecom_relation，实现客户删除感知！
        int newlyMarked = 0;
        if (deletedIdentityIds != null && !deletedIdentityIds.isEmpty()
                && company != null && senderEmployeeKey != null && !senderEmployeeKey.isBlank()) {
            String scope = JdbcWecomDeltaStore.hash("directory/" + company);
            for (Long identityId : deletedIdentityIds) {
                int updated = db.update("""
                        UPDATE crm_wecom_relation
                        SET lost_reason = 'CUSTOMER_DELETED', lost_at = COALESCE(lost_at, ?)
                        WHERE tenant_id = ? AND scope_key = ? AND identity_id = ? AND employee_id = ?
                          AND (lost_reason IS NULL OR lost_reason <> 'CUSTOMER_DELETED')
                        """, syncedTs, tenantId, scope, identityId, senderEmployeeKey);
                if (updated > 0) newlyMarked++;
            }
        }
        return newlyMarked;
    }

    @Transactional
    public void recordRemind(String tenantId, long taskId, long remindedAtMs) {
        db.update("""
                UPDATE crm_wecom_broadcast_task
                SET remind_count = remind_count + 1, last_reminded_at = ?
                WHERE tenant_id = ? AND id = ?
                """, Timestamp.from(Instant.ofEpochMilli(remindedAtMs)), tenantId, taskId);
    }
}
