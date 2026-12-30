package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.WecomTransfer.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 企微离职待分配客户与分配批次持久化仓储。 */
@Repository
public class JdbcWecomTransferStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;

    public JdbcWecomTransferStore(JdbcTemplate db) {
        this.db = db;
        this.sql = new NamedParameterJdbcTemplate(db);
    }

    public record DirectorySnapshot(long generation, String company, List<TakeoverAccount> activeTakeovers) {}

    public record UnassignedTarget(
            long identityId,
            String externalUserid,
            String customerName,
            String displayId,
            String handoverUserid,
            String handoverName,
            String handoverDepartmentName,
            long dimissionTime,
            boolean hasActiveSales,
            boolean inProgress) {}

    public record TransferItemInsert(
            long id,
            long batchId,
            long identityId,
            String externalUserid,
            String customerName,
            String displayId,
            String handoverUserid,
            String handoverName,
            String handoverDepartmentName,
            String takeoverEmployeeId,
            String takeoverUserid,
            String takeoverName,
            String takeoverDepartmentName,
            int submitErrcode,
            String submitErrmsg,
            String takeoverStatus,
            long createdAt) {}

    public DirectorySnapshot directorySnapshot(String tenantId) {
        Head h = WecomDirectory.head(db, tenantId, false);
        if (h == null) return null;
        var active = Arrays.stream(h.accounts())
                .filter(a -> a.enabled() && a.employee() != null && a.uid() != null && !a.uid().isBlank())
                .sorted(Comparator.comparing((Account a) -> a.team() == null ? "" : a.team())
                        .thenComparing(a -> a.name() == null ? "" : a.name())
                        .thenComparing(a -> Boolean.FALSE.equals(a.primary()) ? 1 : 0))
                .map(a -> new TakeoverAccount(
                        a.employee(), a.name(), a.department(), a.team(),
                        a.uid(), !Boolean.FALSE.equals(a.primary())))
                .toList();
        return new DirectorySnapshot(h.generation(), h.company(), active);
    }

    public List<DepartedOwner> listDepartedOwners(String tenantId, String company) {
        String scope = JdbcWecomDeltaStore.hash("directory/" + company);
        var params = Map.of("tenant", tenantId, "source", scope);
        return sql.query("""
                SELECT u.handover_userid,
                       MAX(u.handover_name) AS handover_name,
                       MAX(u.handover_employee_code) AS emp_code,
                       MAX(u.handover_department_id) AS dept_id,
                       MAX(u.handover_department_name) AS dept_name,
                       MAX(u.dimission_time) AS dim_time,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN EXISTS (
                           SELECT 1 FROM crm_wecom_relation r
                           WHERE r.tenant_id = u.tenant_id AND r.scope_key = :source
                             AND r.identity_id = u.identity_id AND r.active = 1
                             AND r.source_type = 'DIRECTORY_SALES'
                       ) THEN 0 ELSE 1 END) AS pure_cnt,
                       SUM(CASE WHEN EXISTS (
                           SELECT 1 FROM crm_wecom_transfer_item ti
                           WHERE ti.tenant_id = u.tenant_id AND ti.identity_id = u.identity_id
                             AND ti.handover_userid = CAST(u.handover_userid AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_general_ci
                             AND ti.takeover_status IN ('SUBMITTED', 'WAITING')
                       ) THEN 1 ELSE 0 END) AS in_progress_cnt
                FROM crm_wecom_unassigned u
                WHERE u.tenant_id = :tenant AND u.resolved IS NULL
                GROUP BY u.handover_userid
                ORDER BY total_cnt DESC, dim_time DESC
                """, params, (rs, i) -> {
            String uid = new String(rs.getBytes(1), StandardCharsets.UTF_8);
            String name = rs.getString(2);
            return new DepartedOwner(
                    uid,
                    name != null && !name.isBlank() ? name : uid,
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getTimestamp(6).getTime(),
                    rs.getInt(7),
                    rs.getInt(8),
                    rs.getInt(9));
        });
    }

    public List<UnassignedTarget> findTargets(
            String tenantId, String company, List<Long> identityIds, String handoverUserid) {
        String scope = JdbcWecomDeltaStore.hash("directory/" + company);
        var params = new HashMap<String, Object>();
        params.put("tenant", tenantId);
        params.put("source", scope);
        StringBuilder where = new StringBuilder(" WHERE u.tenant_id = :tenant AND u.resolved IS NULL ");
        if (identityIds != null && !identityIds.isEmpty()) {
            where.append(" AND u.identity_id IN (:ids) ");
            params.put("ids", identityIds);
        }
        if (handoverUserid != null && !handoverUserid.isBlank()) {
            where.append(" AND u.handover_userid = :huid ");
            params.put("huid", handoverUserid.getBytes(StandardCharsets.UTF_8));
        }
        return sql.query("""
                SELECT u.identity_id, i.external_userid, i.display_name, u.handover_userid,
                       u.handover_name, u.handover_department_name, u.dimission_time,
                       EXISTS (
                           SELECT 1 FROM crm_wecom_relation r
                           WHERE r.tenant_id = u.tenant_id AND r.scope_key = :source
                             AND r.identity_id = u.identity_id AND r.active = 1
                             AND r.source_type = 'DIRECTORY_SALES'
                       ) AS has_sales,
                       EXISTS (
                           SELECT 1 FROM crm_wecom_transfer_item ti
                           WHERE ti.tenant_id = u.tenant_id AND ti.identity_id = u.identity_id
                             AND ti.handover_userid = CAST(u.handover_userid AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_general_ci
                             AND ti.takeover_status IN ('SUBMITTED', 'WAITING')
                       ) AS in_progress
                FROM crm_wecom_unassigned u
                JOIN crm_wecom_identity i ON i.tenant_id = u.tenant_id AND i.id = u.identity_id
                """ + where + " ORDER BY u.dimission_time DESC, u.identity_id DESC", params, (rs, idx) -> {
            String ext = rs.getString(2);
            String displayId = "••••" + ext.substring(Math.max(0, ext.length() - 4));
            String hUid = new String(rs.getBytes(4), StandardCharsets.UTF_8);
            String hName = rs.getString(5);
            return new UnassignedTarget(
                    rs.getLong(1),
                    ext,
                    rs.getString(3),
                    displayId,
                    hUid,
                    hName != null && !hName.isBlank() ? hName : hUid,
                    rs.getString(6),
                    rs.getTimestamp(7).getTime(),
                    rs.getInt(8) == 1,
                    rs.getInt(9) == 1);
        });
    }

    @Transactional
    public void saveBatch(
            long batchId,
            String tenantId,
            String mode,
            String handoverUserid,
            boolean skipExistingSales,
            int totalCount,
            int acceptedCount,
            int failedCount,
            String operatorUserId,
            String operatorName,
            long createdAtMs,
            List<TransferItemInsert> items) {
        db.update("""
                INSERT INTO crm_wecom_transfer_batch(
                    id, tenant_id, mode, handover_userid, skip_existing_sales,
                    total_count, accepted_count, failed_count, operator_user_id, operator_name, created_at)
                VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                batchId, tenantId, mode, handoverUserid, skipExistingSales ? 1 : 0,
                totalCount, acceptedCount, failedCount, operatorUserId, operatorName,
                Timestamp.from(Instant.ofEpochMilli(createdAtMs)));
        var args = new ArrayList<Object[]>(items.size());
        for (var it : items) {
            args.add(new Object[]{
                    it.id(), tenantId, it.batchId(), it.identityId(), it.externalUserid(),
                    it.customerName(), it.displayId(), it.handoverUserid(), it.handoverName(),
                    it.handoverDepartmentName(), it.takeoverEmployeeId(), it.takeoverUserid(),
                    it.takeoverName(), it.takeoverDepartmentName(), it.submitErrcode(),
                    it.submitErrmsg(), it.takeoverStatus(), Timestamp.from(Instant.ofEpochMilli(it.createdAt()))
            });
        }
        for (int s = 0; s < args.size(); s += 300) {
            db.batchUpdate("""
                    INSERT INTO crm_wecom_transfer_item(
                        id, tenant_id, batch_id, identity_id, external_userid, customer_name, display_id,
                        handover_userid, handover_name, handover_department_name,
                        takeover_employee_id, takeover_userid, takeover_name, takeover_department_name,
                        submit_errcode, submit_errmsg, takeover_status, created_at)
                    VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, args.subList(s, Math.min(s + 300, args.size())));
        }
    }

    public List<TransferBatchView> listBatches(String tenantId, int limit) {
        return db.query("""
                SELECT b.id, b.mode, b.handover_userid, b.skip_existing_sales,
                       b.total_count, b.accepted_count, b.failed_count,
                       b.operator_name, b.created_at,
                       COALESCE(SUM(CASE WHEN i.takeover_status = 'COMPLETED' THEN 1 ELSE 0 END), 0) AS completed_cnt,
                       COALESCE(SUM(CASE WHEN i.takeover_status IN ('SUBMITTED', 'WAITING') THEN 1 ELSE 0 END), 0) AS waiting_cnt,
                       COALESCE(SUM(CASE WHEN i.takeover_status IN ('REJECTED', 'LIMIT_EXCEEDED') THEN 1 ELSE 0 END), 0) AS rejected_cnt
                FROM crm_wecom_transfer_batch b
                LEFT JOIN crm_wecom_transfer_item i ON i.tenant_id = b.tenant_id AND i.batch_id = b.id
                WHERE b.tenant_id = ?
                GROUP BY b.id
                ORDER BY b.created_at DESC, b.id DESC
                LIMIT ?
                """, (rs, idx) -> new TransferBatchView(
                Long.toString(rs.getLong(1)),
                rs.getString(2),
                rs.getString(3),
                rs.getInt(4) == 1,
                rs.getInt(5),
                rs.getInt(6),
                rs.getInt(7),
                rs.getInt(10),
                rs.getInt(11),
                rs.getInt(12),
                rs.getString(8),
                rs.getTimestamp(9).getTime(),
                List.of()), tenantId, limit);
    }

    public TransferBatchView findBatch(String tenantId, long batchId) {
        var header = db.query("""
                SELECT id, mode, handover_userid, skip_existing_sales,
                       total_count, accepted_count, failed_count, operator_name, created_at
                FROM crm_wecom_transfer_batch
                WHERE tenant_id = ? AND id = ?
                """, (rs, idx) -> new Object[]{
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4) == 1,
                rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getString(8), rs.getTimestamp(9).getTime()
        }, tenantId, batchId).stream().findFirst().orElse(null);
        if (header == null) return null;
        var items = listBatchItems(tenantId, batchId);
        int completed = 0, waiting = 0, rejected = 0;
        for (var it : items) {
            switch (it.status()) {
                case "COMPLETED" -> completed++;
                case "SUBMITTED", "WAITING" -> waiting++;
                case "REJECTED", "LIMIT_EXCEEDED" -> rejected++;
                default -> {}
            }
        }
        return new TransferBatchView(
                Long.toString((Long) header[0]),
                (String) header[1],
                (String) header[2],
                (Boolean) header[3],
                (Integer) header[4],
                (Integer) header[5],
                (Integer) header[6],
                completed,
                waiting,
                rejected,
                (String) header[7],
                (Long) header[8],
                items);
    }

    public record SyncRow(long itemId, String externalUserid, String handoverUserid, String takeoverUserid, String status) {}

    public List<SyncRow> findSyncableItems(String tenantId, long batchId) {
        return db.query("""
                SELECT id, external_userid, handover_userid, takeover_userid, takeover_status
                FROM crm_wecom_transfer_item
                WHERE tenant_id = ? AND batch_id = ? AND submit_errcode = 0
                """, (rs, idx) -> new SyncRow(
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), tenantId, batchId);
    }

    @Transactional
    public void updateItemSyncStatus(String tenantId, List<Object[]> updates) {
        if (updates.isEmpty()) return;
        db.batchUpdate("""
                UPDATE crm_wecom_transfer_item
                SET takeover_status = ?, takeover_time = ?, submit_errmsg = COALESCE(?, submit_errmsg), last_synced_at = ?
                WHERE tenant_id = ? AND id = ?
                """, updates);
    }

    private List<TransferItemView> listBatchItems(String tenantId, long batchId) {
        return db.query("""
                SELECT id, identity_id, customer_name, display_id,
                       handover_userid, handover_name, handover_department_name,
                       takeover_employee_id, takeover_userid, takeover_name, takeover_department_name,
                       takeover_status, submit_errcode, submit_errmsg,
                       takeover_time, created_at, last_synced_at
                FROM crm_wecom_transfer_item
                WHERE tenant_id = ? AND batch_id = ?
                ORDER BY id ASC
                """, (rs, idx) -> {
            Timestamp takeoverTs = rs.getTimestamp(15);
            Timestamp syncedTs = rs.getTimestamp(17);
            return new TransferItemView(
                    Long.toString(rs.getLong(1)),
                    Long.toString(rs.getLong(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getString(7),
                    rs.getString(8),
                    rs.getString(9),
                    rs.getString(10),
                    rs.getString(11),
                    rs.getString(12),
                    rs.getInt(13),
                    rs.getString(14),
                    takeoverTs == null ? null : takeoverTs.getTime(),
                    rs.getTimestamp(16).getTime(),
                    syncedTs == null ? null : syncedTs.getTime());
        }, tenantId, batchId);
    }
}
