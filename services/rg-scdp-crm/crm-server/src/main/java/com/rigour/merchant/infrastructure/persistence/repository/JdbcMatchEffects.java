package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.CorrectionGuard.check;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.StoreMatch;
import com.rigour.merchant.application.port.out.MatchEffects;
import com.rigour.shared.cache.QueryCache;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(isolation=Isolation.READ_COMMITTED)
public class JdbcMatchEffects implements MatchEffects {
    private final JdbcTemplate db;
    private final ObjectMapper json=new ObjectMapper();
    @Autowired(required=false) private QueryCache cache=QueryCache.disabled();
    public JdbcMatchEffects(JdbcTemplate db){this.db=db;}
    public void local(Effect e){
        check("CRM".equals(e.target()));
        check(e.revision()>0 && e.documents()==0 && e.cents()==0 && e.ownershipChanges()==0 && e.fromMs()<e.untilMs()
                && e.stream()!=null && e.stream().matches("[0-9a-f]{64}") && e.snapshot()!=null && e.snapshot().matches("[0-9a-f]{64}"));
        var digest=StoreMatch.digest(json.writeValueAsBytes(e));
        var rows=db.queryForList("""
                SELECT revision,digest FROM crm_match_effect_inbox WHERE tenant_id=? AND stream_key=?
                ORDER BY revision DESC LIMIT 1 FOR UPDATE
                """,e.tenant(),e.stream());
        long last=rows.isEmpty()?0:((Number)rows.getFirst().get("revision")).longValue();
        if(e.revision()==last){check(digest.equals(rows.getFirst().get("digest")));return;}
        check(e.revision()==last+1);
        db.update("INSERT INTO crm_match_effect_inbox VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))",
                e.tenant(),e.stream(),e.revision(),e.id().toString(),digest);
        cache.changed(e.tenant());
    }
    public List<Delivery> claim(String t){
        var rows=db.queryForList("""
                SELECT o.*,c.stream_key,c.snapshot_hash FROM crm_match_effect_outbox o JOIN crm_match_correction c
                    ON c.tenant_id=o.tenant_id AND c.id=o.correction_id
                WHERE o.tenant_id=? AND c.state NOT IN ('CLOSED','DEAD') AND o.state IN ('PENDING','SENDING')
                    AND o.next_at<=UTC_TIMESTAMP(6) ORDER BY o.next_at,o.correction_id,o.target LIMIT 4 FOR UPDATE SKIP LOCKED
                """,t);
        var deliveries=new ArrayList<Delivery>();
        for(var row:rows){
            var bytes=(byte[])row.get("payload");
            var e=json.readValue(bytes,Effect.class);
            String id=e.id().toString();
            check(StoreMatch.digest(bytes).equals(row.get("digest")) && t.equals(e.tenant()) && id.equals(row.get("correction_id"))
                    && e.stream().equals(row.get("stream_key")) && e.snapshot().equals(row.get("snapshot_hash"))
                    && e.target().equals(row.get("target")) && e.revision()==((Number)row.get("revision")).longValue()
                    && e.fromMs()==((Number)row.get("from_ms")).longValue() && e.untilMs()==((Number)row.get("until_ms")).longValue());
            UUID lease=UUID.randomUUID();
            db.update("""
                    UPDATE crm_match_effect_outbox SET state='SENDING',lease_id=?,next_at=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND
                    WHERE tenant_id=? AND correction_id=? AND target=?
                    """,lease.toString(),t,id,e.target());
            db.update("""
                    UPDATE crm_match_correction SET state='DISPATCHING',version=version+1
                    WHERE tenant_id=? AND id=? AND state='PENDING'
                    """,t,id);
            deliveries.add(new Delivery(e,lease,System.currentTimeMillis()+45000));
        }
        return deliveries;
    }
    public void complete(Delivery d,String signature){
        check(signature!=null && signature.matches("[a-f0-9]{64}") && d.deadline()>System.currentTimeMillis());
        finish(d,signature);
    }
    public void fail(Delivery d){finish(d,null);}
    private void finish(Delivery d,String signature){
        var e=d.effect();
        String t=e.tenant(),id=e.id().toString();
        var rows=db.queryForList("""
                SELECT * FROM crm_match_correction WHERE tenant_id=? AND id=? AND stream_key=? AND revision=? FOR UPDATE
                """,t,id,e.stream(),e.revision());
        check(rows.size()==1);
        var c=rows.getFirst();
        String key=" WHERE tenant_id=? AND correction_id=? AND target=? AND lease_id=? AND state='SENDING' AND digest=?";
        var args=new ArrayList<Object>(List.of(t,id,e.target(),d.lease().toString(),StoreMatch.digest(json.writeValueAsBytes(e))));
        int updated;
        if(signature==null)updated=db.update("""
                UPDATE crm_match_effect_outbox SET state=IF(attempts>=4,'DEAD','PENDING'),
                    next_at=TIMESTAMPADD(SECOND,30*POW(2,attempts),UTC_TIMESTAMP(6)),attempts=attempts+1,lease_id=NULL
                """+key,args.toArray());
        else{
            args.addFirst(signature);
            updated=db.update("UPDATE crm_match_effect_outbox SET state='ACK',receipt=?,ack_at=UTC_TIMESTAMP(6)"+key,args.toArray());
        }
        if(updated==0)return;
        if(signature!=null)check(d.deadline()>System.currentTimeMillis());
        var states=db.queryForList("SELECT state FROM crm_match_effect_outbox WHERE tenant_id=? AND correction_id=? FOR UPDATE",String.class,t,id);
        check(states.size()==2);
        boolean done=states.stream().allMatch("ACK"::equals);
        String state=done?"CLOSED":states.contains("DEAD")?"DEAD":states.contains("ACK")?"PARTIAL":
                states.contains("SENDING")?"DISPATCHING":"PENDING";
        if(done){
            var expected=hash(List.of(t,"A",c.get("decision_id"),c.get("old_store").toString(),c.get("new_store").toString(),
                    c.get("old_person").toString(),c.get("new_person").toString(),c.get("from_ms"),c.get("until_ms"),List.of(),0,0,0));
            check(expected.equals(c.get("snapshot_hash")) && expected.equals(e.snapshot())
                    && e.documents()==0 && e.cents()==0 && e.ownershipChanges()==0);
            check(db.update("UPDATE crm_match_correction_guard SET pending_id=NULL WHERE tenant_id=? AND pending_id=?",t,id)>=3);
        }
        db.update("""
                UPDATE crm_match_correction SET state=?,version=version+1,closed_at=IF(?,UTC_TIMESTAMP(6),NULL)
                WHERE tenant_id=? AND id=?
                """,state,done,t,id);
    }
}
