package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.StoreReminders.*;
import static com.rigour.shared.core.time.WorkbenchHistory.START;
import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.HOURS;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.application.port.out.StoreReminderStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.cache.QueryCache;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** One snapshot and classification for both the home counts and the drill-down. No lifecycle writes. */
@Repository
public class JdbcStoreReminderStore implements StoreReminderStore {
    private final JdbcTemplate db;
    @Autowired(required=false) private QueryCache cache = QueryCache.disabled();
    public JdbcStoreReminderStore(JdbcTemplate db) { this.db = db; }

    private static final String STORES = """
             FROM crm_store_summary q
             JOIN crm_store_master s ON s.tenant_id=q.tenant_id AND s.id=q.store_id
             JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.store_id=q.store_id AND o.id=q.current_ownership_id
            """;
    private static final String OWN = """
             WHERE q.tenant_id=? AND q.owner_employee_id=? AND q.pool_type='PRIVATE'
               AND q.record_status='ACTIVE' AND s.record_status='ACTIVE' AND q.business_status<>'CLOSED'
               AND q.admin_area_version=? AND o.owner_employee_id=q.owner_employee_id
               AND o.ended_at IS NULL AND o.started_at<=?
            """;
    private static final String LABELS = """
            q.store_id,o.id AS ownership_id,s.name,s.address,q.province_code,q.city_code,q.admin_area_code,
            """;
    private static final String EVENTS = """
              e.tenant_id=q.tenant_id AND e.store_id=q.store_id AND e.ownership_id=o.id
              AND e.actor_employee_id=q.owner_employee_id AND e.object_type='STORE_CONTACT_LOG'
              AND e.event_type IN ('FOLLOWUP_PHONE','FOLLOWUP_WECOM')
              AND e.occurred_at>=o.started_at AND e.occurred_at>=? AND e.occurred_at<=?
            """;
    // Match the completed on-site visit rule used by JdbcStoreLifecycleStore.protectionVisitAt.
    // An interrupted capture, a check-in without submission, or a cancelled visit never satisfies first visit.
    private static final String FACTS = """
            o.started_at,o.acquire_type,o.deadline_at,o.hold_reason,o.last_valid_order_at,
            q.last_order_at,q.cooperation_status,q.first_cooperated_at,s.historical_cooperation_confirmed,
            (SELECT MAX(v.checkin_accepted_at) FROM crm_visit v
              WHERE v.tenant_id=q.tenant_id AND v.store_id=q.store_id AND v.ownership_id=o.id
                AND v.salesperson_id=q.owner_employee_id AND v.work_mode='OWNER'
                AND v.status_code IN ('SUBMITTED','EFFECTIVE','INVALID')
                AND COALESCE(v.review_source,'') NOT IN ('CANCELLED','RISK','WORK_DAY_CUTOFF','PERMISSION_LOST')
                AND v.checkin_accepted_at>=o.started_at AND v.checkin_accepted_at>=?
                AND v.checkin_accepted_at<=? AND v.checked_out_at<=? AND v.submitted_at<=?) AS visit_at,
            (SELECT MAX(e.occurred_at) FROM crm_store_event e WHERE
            """ + EVENTS + ") AS contact_at ";

    private static Instant time(ResultSet r, String column) throws SQLException {
        Timestamp value = r.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
    private static Instant later(Instant a, Instant b) {
        return a == null || (b != null && b.isAfter(a)) ? b : a;
    }
    private record Due(String kind, Instant base, Instant date) {
        boolean overdue(Instant now) {
            return FIRST.equals(kind) && !now.isBefore(date);
        }
    }
    private static Due classify(ResultSet r, Rules rules, Instant now) throws SQLException {
        var visit = time(r, "visit_at");
        var start = time(r, "started_at");
        if (visit == null && "CLAIM".equals(r.getString("acquire_type")) && !start.isBefore(START))
            return new Due(FIRST, start, start.plus(rules.firstHours(), HOURS));

        // CRM merges valid current and linked historical orders, and rolls the date back on cancellation.
        var order = time(r, "last_order_at");
        var touch = later(visit, time(r, "contact_at"));
        String hold = r.getString("hold_reason");
        if (order == null) {
            if (visit == null || !"NEVER".equals(r.getString("cooperation_status"))
                    || time(r,"first_cooperated_at") != null || time(r,"last_valid_order_at") != null
                    || r.getBoolean("historical_cooperation_confirmed") || "SOURCE_UNAVAILABLE".equals(hold))
                return null;
            var due = touch.plus(rules.noOrderDays(), DAYS);
            return now.isBefore(due) ? null : new Due(NO_ORDER, touch, due);
        }
        if (order.isBefore(START) || order.isAfter(now) || (touch != null && touch.isAfter(order))) return null;
        var due = order.plus(rules.revisitDays(), DAYS);
        if (!now.isBefore(due)) return new Due(REVISIT, order, due);
        var deadline = time(r, "deadline_at");
        if (hold == null && deadline != null && deadline.isAfter(now) && !deadline.isAfter(due)
                && !deadline.isAfter(now.plus(rules.dueSoonHours(), HOURS)))
            return new Due(EXPIRING, order, deadline);
        return null;
    }

    private static String address(StoreScope scope, ResultSet r) throws SQLException {
        var names = new LinkedHashSet<String>();
        var street = Objects.toString(r.getString("address"), "").strip();
        for (String field : List.of("province_code", "city_code", "admin_area_code")) {
            var code = r.getString(field);
            var node = code == null ? null : scope.nodes().get(code);
            if (node != null && !street.contains(node.name())) names.add(node.name());
        }
        return (String.join("", names) + " " + street).strip();
    }
    private static String where(StoreScope read, Instant now, List<Object> args, String id) {
        var predicate = StoreScopeSql.compile(read);
        Collections.addAll(args, read.access().tenantId(), read.access().employeeId(), read.catalog().version(),
                Timestamp.from(now));
        args.addAll(predicate.args());
        if (id != null) args.add(id);
        return OWN + " AND (" + predicate.sql() + ")" + (id == null ? "" : " AND q.store_id=?");
    }

    @FunctionalInterface private interface Visitor {
        void accept(ResultSet r, Due due) throws SQLException;
    }
    private void scan(StoreScope read, StoreScope write, Instant now, Rules rules, boolean details,
                      String storeId, Visitor visitor) {
        var args = new ArrayList<Object>();
        String writable = "0";
        if (write != null) {
            var p = StoreScopeSql.compile(write);
            writable = "(" + p.sql() + ")";
            args.addAll(p.args());
        }
        var t = Timestamp.from(now);
        Collections.addAll(args, Timestamp.from(START), t, t, t, Timestamp.from(START), t);
        var sql = "SELECT " + writable + " AS writable," + (details ? LABELS : "") + FACTS + STORES
                + where(read, now, args, storeId);
        db.query(sql, (RowCallbackHandler) r -> visitor.accept(r, classify(r, rules, now)), args.toArray());
    }
    @Override public Summary summary(StoreScope read, Rules rules, Instant now) {
        var counts = new HashMap<String, Long>();
        scan(read, null, now, rules, false, null, (r, due) -> {
            if (due == null) return;
            counts.merge(due.kind(), 1L, Long::sum);
            if (due.overdue(now)) counts.merge(OVERDUE, 1L, Long::sum);
        });
        return new Summary(counts.getOrDefault(FIRST, 0L), counts.getOrDefault(NO_ORDER, 0L),
                counts.getOrDefault(REVISIT, 0L), counts.getOrDefault(EXPIRING, 0L),
                counts.getOrDefault(OVERDUE, 0L), rules.firstHours(), rules.noOrderDays(), rules.revisitDays(), now);
    }

    private void history(StoreScope read, Instant now, Consumer<Item> sink) {
        var args = new ArrayList<Object>();
        Collections.addAll(args, Timestamp.from(START), Timestamp.from(now), read.access().userId());
        var sql = "SELECT " + LABELS + "e.id,e.occurred_at,e.event_type,e.reason " + STORES
                + " JOIN crm_store_event e ON " + EVENTS + " AND e.actor_user_id=?" + where(read, now, args, null);
        db.query(sql, (RowCallbackHandler) r -> sink.accept(new Item(r.getString("id"), r.getString("store_id"),
                r.getString("ownership_id"), r.getString("name"), address(read, r), HISTORY, null, null, null,
                false, false, time(r, "occurred_at"), r.getString("event_type").substring("FOLLOWUP_".length()),
                r.getString("reason"))), args.toArray());
    }
    private static Cursor key(Item item) {
        return new Cursor(item.recordedAt() != null ? item.recordedAt() : item.dueAt(), Long.parseLong(item.id()));
    }
    private static String cursor(String kind, Cursor key) {
        return kind + "-" + key.time().getEpochSecond() + "-" + key.time().getNano()/1000 + "-" + key.id();
    }
    @Override public Page page(StoreScope read, StoreScope write, Rules rules, Instant now,
                               String kind, Cursor after, int size) {
        var byTime = Comparator.comparing(Cursor::time).thenComparingLong(Cursor::id);
        var order = HISTORY.equals(kind) ? byTime.reversed() : byTime;
        var compare = Comparator.comparing(JdbcStoreReminderStore::key, order);
        // Keyset pagination: deleting an earlier resolved reminder never skips the next store.
        var selected = new PriorityQueue<Item>(size+1, compare.reversed());
        long[] total = {0};
        Consumer<Item> collect = item -> {
            total[0]++;
            if (after != null && order.compare(key(item), after) <= 0) return;
            selected.offer(item);
            if (selected.size() > size+1) selected.poll();
        };
        if (HISTORY.equals(kind)) history(read, now, collect);
        else scan(read, write, now, rules, true, null, (r, due) -> {
            if (due == null) return;
            // Filter before counting and pagination, including when a store reaches the 24h boundary.
            boolean overdue = due.overdue(now);
            if (OVERDUE.equals(kind) ? !overdue : !kind.equals(due.kind())) return;
            String id = r.getString("store_id");
            collect.accept(new Item(id, id, r.getString("ownership_id"), r.getString("name"), address(read, r),
                    kind, due.base(), due.date(), time(r, "deadline_at"), overdue,
                    !FIRST.equals(due.kind()) && r.getBoolean("writable"), null, null, null));
        });
        var rows = selected.stream().sorted(compare).limit(size).toList();
        String next = selected.size() > size ? cursor(kind, key(rows.getLast())) : null;
        return new Page(kind, total[0], rows, next, rules.firstHours(), rules.noOrderDays(), rules.revisitDays());
    }

    private static void check(boolean ok) {
        if (!ok) throw new StateConflictException("门店、订单或跟进记录已变化，请刷新待办后重试");
    }
    private static void require(boolean ok) {
        if (!ok) throw new AuthorizationDeniedException("crm:store:visit-write");
    }
    private Receipt previous(StoreScope read, String id, RecordContact c, String anchor) {
        var a = read.access();
        var rows = db.query("""
                SELECT id,store_id,ownership_id,actor_user_id,actor_employee_id,object_type,event_type,
                       reason,evidence_ref,request_id,occurred_at FROM crm_store_event
                WHERE tenant_id=? AND request_id=? AND event_seq=0
                """, (r,n) -> {
            check("STORE_CONTACT_LOG".equals(r.getString("object_type")) && id.equals(r.getString("store_id"))
                    && c.requestId().equals(r.getString("request_id"))
                    && c.ownershipId().equals(r.getString("ownership_id"))
                    && a.userId().equals(r.getString("actor_user_id")) && a.employeeId().equals(r.getString("actor_employee_id"))
                    && ("FOLLOWUP_" + c.channel()).equals(r.getString("event_type"))
                    && c.note().strip().equals(r.getString("reason")) && anchor.equals(r.getString("evidence_ref")));
            return new Receipt(r.getString("id"), id, c.channel(), time(r,"occurred_at"));
        }, a.tenantId(), c.requestId());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Override @Transactional(isolation=Isolation.READ_COMMITTED)
    public Receipt recordContact(StoreScope read, StoreScope write, Rules rules, Supplier<Instant> clock,
                                 String storeId, RecordContact c) {
        var a = read.access();
        var tenant = a.tenantId();
        require(write != null && tenant.equals(write.access().tenantId()) && a.userId().equals(write.access().userId())
                && a.employeeId().equals(write.access().employeeId()) && read.catalog().version().equals(write.catalog().version()));
        // Same lock order as customer edits. Recheck both scopes, current cycle and trigger before writing.
        require(db.queryForList("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",
                tenant, storeId).size()==1);
        require(db.queryForList("SELECT store_id FROM crm_store_summary WHERE tenant_id=? AND store_id=? FOR UPDATE",
                tenant, storeId).size()==1);
        check(db.queryForList("""
                SELECT id FROM crm_store_ownership WHERE tenant_id=? AND store_id=? AND id=?
                  AND ended_at IS NULL FOR UPDATE
                """, tenant, storeId, c.ownershipId()).size()==1);
        // A later request can win the lock. A pre-lock cutoff would hide its committed
        // contact from the losing request and allow two different notes for one reminder.
        var now = clock.get();
        var live = new ArrayList<Due>();
        scan(read, write, now, rules, true, storeId, (r,due) -> {
            require(r.getBoolean("writable") && c.ownershipId().equals(r.getString("ownership_id")));
            live.add(due);
        });
        require(live.size()==1);
        String anchor = c.kind() + "|" + c.baseAt();
        var replay = previous(read, storeId, c, anchor);
        if (replay != null) return replay;
        var due = live.getFirst();
        check(due != null && !FIRST.equals(due.kind()) && due.kind().equals(c.kind()) && due.base().equals(c.baseAt()));
        long eventId = IdWorker.getId();
        try {
            db.update("""
                    INSERT INTO crm_store_event(id,tenant_id,store_id,ownership_id,object_type,object_id,event_type,
                        actor_user_id,actor_employee_id,occurred_at,reason,evidence_ref,request_id,event_seq)
                    VALUES(?,?,?,?,'STORE_CONTACT_LOG',?,?,?,?,?,?,?,?,0)
                    """, eventId, tenant, storeId, c.ownershipId(), eventId, "FOLLOWUP_" + c.channel(),
                    a.userId(), a.employeeId(), Timestamp.from(now), c.note().strip(), anchor, c.requestId());
        } catch (DuplicateKeyException e) {
            throw new StateConflictException("本次请求已处理，请刷新跟进记录");
        }
        cache.changed(tenant);
        return new Receipt(Long.toString(eventId), storeId, c.channel(), now);
    }
}
