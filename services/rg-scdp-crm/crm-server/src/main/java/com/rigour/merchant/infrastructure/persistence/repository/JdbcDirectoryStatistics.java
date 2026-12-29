package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.application.port.out.DirectoryStatistics;
import com.rigour.merchant.api.v1.model.RegionalReach.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcDirectoryStatistics implements DirectoryStatistics {
    private final JdbcTemplate db;
    public JdbcDirectoryStatistics(JdbcTemplate db){this.db=db;}

    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public SalesSnapshot snapshot(UUID tenant){
        var h=head(db,tenant.toString(),false);
        long age=h==null?-1:Instant.now().getEpochSecond()-h.generation();
        if(age<0 || age>=TTL)
            return new SalesSnapshot(tenant,0,List.of(),null,null);
        var sellers=new LinkedHashMap<String,SalesAccount>();
        for(var a:h.accounts())if(a.employee()!=null)
            sellers.put(a.employee(),new SalesAccount(a.employee(),a.code(),a.department(),new HashMap<>()));
        var localIds=new HashMap<Long,Integer>();
        db.query("""
            SELECT employee_id,identity_id,added_at FROM crm_wecom_relation
            WHERE tenant_id=? AND scope_key=? AND active=1 AND source_type='DIRECTORY_SALES'
            """,r->{
            var date=r.getTimestamp(3).toInstant().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
            sellers.get(r.getString(1)).days().computeIfAbsent(date,k->new ArrayList<>())
                    .add(localIds.computeIfAbsent(r.getLong(2),k->localIds.size()));
        },tenant.toString(),JdbcWecomDeltaStore.hash("directory/"+h.company()));
        var summary=JSON.readValue(h.summary(),new tools.jackson.core.type.TypeReference<Map<String,Integer>>(){});
        if(localIds.size()!=summary.get("sales"))throw new IllegalStateException("企微去重人数与同步记录不一致");
        return new SalesSnapshot(tenant,h.generation(),List.copyOf(sellers.values()),h.excludedTestCode(),summary);
    }
}
