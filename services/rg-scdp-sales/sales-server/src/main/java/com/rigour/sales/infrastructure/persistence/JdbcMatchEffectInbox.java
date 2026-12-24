package com.rigour.sales.infrastructure.persistence;

import com.rigour.merchant.api.v1.model.MatchCorrection.Effect;
import com.rigour.merchant.api.v1.model.StoreMatch;
import com.rigour.sales.application.port.out.MatchEffectInbox;
import com.rigour.shared.cache.QueryCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcMatchEffectInbox implements MatchEffectInbox {
    private final JdbcTemplate db;
    private final ObjectMapper json=new ObjectMapper();
    @Autowired(required=false) private QueryCache cache=QueryCache.disabled();
    public JdbcMatchEffectInbox(JdbcTemplate db){this.db=db;}
    private static void check(boolean ok){if(!ok)throw new IllegalStateException("展示刷新版本不连续或内容不一致");}
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void apply(Effect e){
        check("SALES".equals(e.target()));
        check(e.revision()>0 && e.documents()==0 && e.cents()==0 && e.ownershipChanges()==0 && e.fromMs()<e.untilMs()
                && e.stream()!=null && e.stream().matches("[0-9a-f]{64}") && e.snapshot()!=null && e.snapshot().matches("[0-9a-f]{64}"));
        var digest=StoreMatch.digest(json.writeValueAsBytes(e));
        var rows=db.queryForList("""
                SELECT revision,digest FROM sales_match_effect_inbox WHERE tenant_id=? AND stream_key=?
                ORDER BY revision DESC LIMIT 1 FOR UPDATE
                """,e.tenant(),e.stream());
        long last=rows.isEmpty()?0:((Number)rows.getFirst().get("revision")).longValue();
        if(e.revision()==last){check(digest.equals(rows.getFirst().get("digest")));return;}
        check(e.revision()==last+1);
        db.update("INSERT INTO sales_match_effect_inbox VALUES(?,?,?,?,?,UTC_TIMESTAMP(6))",
                e.tenant(),e.stream(),e.revision(),e.id().toString(),digest);
        cache.changed(e.tenant());
    }
}
