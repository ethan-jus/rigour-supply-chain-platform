package com.rigour.sales.infrastructure.persistence;

import static com.rigour.sales.infrastructure.persistence.SalesUuidCodec.*;
import com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.merchant.api.v1.model.WecomScene.Visit;
import com.rigour.sales.application.port.out.PersonLinkOutbox;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcPersonLinkOutbox implements PersonLinkOutbox {
    private final JdbcTemplate db;
    public JdbcPersonLinkOutbox(JdbcTemplate db){this.db=db;}
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public List<Selection> claim(UUID tenant){
        var t=encode(tenant);
        var rows=db.query("""
                SELECT s.* FROM sales_visit_wecom_outbox o JOIN sales_visit_wecom_selection s
                    USING(tenant_id,selection_id,revision)
                WHERE o.tenant_id=? AND o.state='PENDING' AND o.next_attempt<=UTC_TIMESTAMP(6)
                ORDER BY o.next_attempt,o.selection_id LIMIT 10 FOR UPDATE SKIP LOCKED
                """,(r,n)->new Selection(UUID.fromString(r.getString("selection_id")),r.getLong("revision"),
                    new Visit(tenant.toString(),r.getString("actor_id"),r.getString("employee_id"),r.getString("store_id"),
                        r.getString("ownership_id"),r.getString("visit_id"),decode(r.getBytes("capture_id")),r.getLong("cutoff_ms")),
                    r.getString("scope_key"),r.getLong("scope_generation"),r.getLong("binding_revision"),
                    r.getString("account_hash"),r.getString("crm_identity_id"),r.getString("source_type"),
                    r.getString("integration_candidate_id")==null?null:UUID.fromString(r.getString("integration_candidate_id")),
                    r.getLong("added_ms"),r.getString("evidence_version")),t);
        for(var r:rows)db.update("""
                UPDATE sales_visit_wecom_outbox SET next_attempt=TIMESTAMPADD(SECOND,LEAST(1800,30*POW(2,LEAST(attempts,6))),UTC_TIMESTAMP(6)),
                attempts=attempts+1 WHERE tenant_id=? AND selection_id=? AND revision=?
                """,t,r.id().toString(),r.revision());
        return rows;
    }
    public void done(Selection s,Receipt r){
        db.update("""
                UPDATE sales_visit_wecom_outbox SET state=?,receipt_hash=?
                WHERE tenant_id=? AND selection_id=? AND revision=? AND state='PENDING'
                """,r.result(),r.signature(),encode(UUID.fromString(s.visit().tenant())),s.id().toString(),s.revision());
    }
}
