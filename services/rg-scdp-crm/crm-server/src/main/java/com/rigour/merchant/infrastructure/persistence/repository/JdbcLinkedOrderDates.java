package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.application.port.out.LinkedOrderDates;
import com.rigour.shared.cache.QueryCache;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcLinkedOrderDates implements LinkedOrderDates {
    private final JdbcTemplate db;
    private final JdbcStoreLifecycleStore lifecycle;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private QueryCache cache = QueryCache.disabled();

    public JdbcLinkedOrderDates(JdbcTemplate db, JdbcStoreLifecycleStore lifecycle) {
        this.db = db;
        this.lifecycle = lifecycle;
    }

    public List<String> tenants() {
        return db.queryForList("SELECT DISTINCT tenant_id FROM crm_source_store_link WHERE match_source_id IS NULL",String.class);
    }

    private static final String LINKS = """
            SELECT l.id,l.store_id,l.status,q.linked_first_order_at,q.linked_last_order_at
            FROM crm_source_store_link l JOIN crm_store_summary q ON q.tenant_id=l.tenant_id AND q.store_id=l.store_id
            WHERE l.tenant_id=? AND l.match_source_id IS NULL
            """;

    private List<Link> read(String sql,Object... args) {
        return db.query(sql,(r,n) -> new Link(r.getString(1),r.getString(2),"ACTIVE".equals(r.getString(3)),
                new Range(instant(r.getTimestamp(4)),instant(r.getTimestamp(5)))),args);
    }

    public List<Link> links(String tenant) {
        return read(LINKS + " ORDER BY l.store_id,l.id",tenant);
    }

    @Transactional
    public void apply(String tenant,List<Change> changes,Instant now) {
        for (var change : changes) {
            String id = change.storeId();
            // 与门店生命周期同序加锁，再核对上次读到的关联和日期，避免旧响应覆盖后续撤回或新单。
            db.queryForObject("SELECT id FROM crm_store_master WHERE tenant_id=? AND id=? FOR UPDATE",Long.class,tenant,id);
            if (!change.before().equals(read(LINKS + " AND l.store_id=? ORDER BY l.id FOR UPDATE",tenant,id)))
                throw new IllegalStateException("归店关系已更新");
            int changed = db.update("""
                    UPDATE crm_store_summary SET linked_first_order_at=?,linked_last_order_at=?,revision=revision+1,updated_at=?
                    WHERE tenant_id=? AND store_id=?
                    """,timestamp(change.dates().first()),timestamp(change.dates().last()),timestamp(now),tenant,id);
            if (changed != 1) throw new IllegalStateException("门店汇总不存在");
            var nativeDates = db.queryForObject("""
                    SELECT MIN(effective_at),MAX(effective_at) FROM crm_store_order_fact
                    WHERE tenant_id=? AND store_id=? AND valid_order=1
                    """,(r,n) -> new Range(instant(r.getTimestamp(1)),instant(r.getTimestamp(2))),tenant,id);
            lifecycle.projectOrders(tenant,id,nativeDates.first(),nativeDates.last(),now);
        }
        cache.changed(tenant);
    }

    private static Instant instant(Timestamp t) { return t == null ? null : t.toInstant(); }
    private static Timestamp timestamp(Instant t) { return t == null ? null : Timestamp.from(t); }
}
