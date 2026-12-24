package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.api.v1.model.StoreContactModels.Role;
import com.rigour.merchant.application.service.ContactRoles;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/** Keys come from the authorized page, never an unfiltered person-to-store expansion. */
final class JdbcContactRoles {
    record Key(String store, String person) {}
    private final Map<Key,List<Role>> byKey = new HashMap<>();

    JdbcContactRoles(JdbcTemplate jdbc, String tenant, List<Key> keys) {
        for (int i = 0; i < keys.size(); i += 500) {
            var batch = keys.subList(i, Math.min(i + 500, keys.size()));
            var args = new ArrayList<Object>();
            args.add(tenant);
            // Bind BIGINTs exactly. MySQL can round string tuple comparisons for 19-digit IDs.
            batch.forEach(key -> { args.add(Long.valueOf(key.store())); args.add(Long.valueOf(key.person())); });
            jdbc.query("""
                    SELECT store_id, contact_id, role_code, role_name FROM crm_store_contact_role
                    WHERE tenant_id=? AND (store_id,contact_id) IN (
                    """ + String.join(",", Collections.nCopies(batch.size(), "(?,?)")) + ") ORDER BY store_id,contact_id,sort_order",
                    (RowCallbackHandler) rs -> byKey.computeIfAbsent(new Key(rs.getString(1),rs.getString(2)),
                            k -> new ArrayList<>()).add(new Role(rs.getString(3),rs.getString(4))), args.toArray());
        }
    }

    // All contact projections must serialize the same shape during rolling upgrades.
    // Never hide already-written multi-role or dictionary values on rollback.
    List<Role> project(boolean readEnabled, String store, String person, String legacy) {
        var roles = get(store, person, legacy);
        return readEnabled || roles.size() > 1 || roles.getFirst().code().startsWith("D_") ? roles : null;
    }

    private List<Role> get(String store, String person, String legacy) {
        var roles = byKey.get(new Key(store, person));
        if (roles == null) return List.of(ContactRoles.text(legacy));
        if (!roles.getFirst().name().equals(legacy.strip()))
            throw new StateConflictException("门店角色投影不一致，请联系管理员核查");
        return List.copyOf(roles);
    }

    // Caller holds the parent lock (or has just inserted the parent) in this transaction.
    static void replace(JdbcTemplate jdbc, String tenant, Key key, List<Role> roles, Instant now, String actor) {
        jdbc.update("DELETE FROM crm_store_contact_role WHERE tenant_id=? AND store_id=? AND contact_id=?",
                tenant, key.store(), key.person());
        var time = Timestamp.from(now);
        var rows = new ArrayList<Object[]>();
        for (var role : roles) {
            rows.add(new Object[]{tenant,key.store(),key.person(),role.code(),role.name(),rows.size(),time,time,actor,actor});
        }
        jdbc.batchUpdate("""
                INSERT INTO crm_store_contact_role
                (tenant_id,store_id,contact_id,role_code,role_name,sort_order,created_at,updated_at,created_by,updated_by)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, rows);
    }
}
