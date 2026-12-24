package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;
import com.rigour.shared.core.exception.StateConflictException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

final class CorrectionGuard {
    private CorrectionGuard(){}
    static String stream(String id){return hash(List.of("WECOM",id));}
    static void check(boolean ok){
        if(!ok)throw new StateConflictException("关系、权限或预演已变化，请重新核对。在办纠错须等回执齐全。");
    }
    static long lock(JdbcTemplate db,String t,String key){
        db.update("""
                INSERT INTO crm_match_correction_guard(tenant_id,object_key) VALUES(?,?)
                ON DUPLICATE KEY UPDATE object_key=object_key
                """,t,key);
        var row=db.queryForMap("SELECT revision,pending_id FROM crm_match_correction_guard WHERE tenant_id=? AND object_key=? FOR UPDATE",t,key);
        check(row.get("pending_id")==null);
        return ((Number)row.get("revision")).longValue();
    }
    static void checkFree(JdbcTemplate db,String t,String identity){lock(db,t,stream(identity));}
    static void requireAvailable(JdbcTemplate db,String t,String person){
        check(db.queryForList("""
                SELECT pending_id FROM crm_match_correction_guard
                WHERE tenant_id=? AND object_key=? AND pending_id IS NOT NULL FOR SHARE
                """,t,hash(List.of("PERSON",person))).isEmpty());
    }
    static boolean blocked(JdbcTemplate db,String t,String identity,String store,String person,long added){
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM crm_match_correction_guard WHERE tenant_id=? AND object_key=? AND pending_id IS NOT NULL)
                  OR EXISTS(SELECT 1 FROM crm_match_correction_exclusion WHERE tenant_id=? AND identity_id=? AND store_id=?
                    AND contact_id=? AND added_ms=? AND released_by IS NULL)
                """,Boolean.class,t,stream(identity),t,identity,store,person,added);
    }
}
