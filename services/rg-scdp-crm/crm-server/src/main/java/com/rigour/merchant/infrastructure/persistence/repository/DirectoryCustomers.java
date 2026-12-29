package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import com.rigour.merchant.api.v1.model.WecomStatus;
import com.rigour.merchant.application.port.out.WecomCustomerStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;

@Repository
@Primary
@ConditionalOnProperty("crm.directory.inbox")
public class DirectoryCustomers implements WecomCustomerStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;
    private final String secret;
    public DirectoryCustomers(JdbcTemplate db,@Value("${CRM_DIRECTORY_KEY}") String secret){
        this.db=db;this.sql=new NamedParameterJdbcTemplate(db);this.secret=secret;
    }
    public boolean directory(){return true;}
    static boolean permits(StoreScope s,Account a){
        return !s.access().personalLimitEnabled() && s.access().grants().stream().anyMatch(g->g.national() &&
                ("ALL".equals(g.ownerScope()) || a!=null && a.employee()!=null && "DEPARTMENT".equals(g.ownerScope())
                && g.departmentIds().stream().anyMatch(d->s.departmentMembers().getOrDefault(d+":"+g.descendants(),List.of()).contains(a.code()))));
    }
    private static boolean right(Access access,String name,Account user,boolean mine){
        var s=access.rights().get(name);
        return s!=null && (mine || permits(s,user));
    }
    static boolean visible(Access a,Account u,boolean mine){
        if(mine)return u!=null && u.employee()!=null && u.employee().equals(a.self()) && u.code().equals(a.page().access().employeeCode());
        return permits(a.page(),u) && permits(a.base(),u) && right(a,"status",u,false) && right(a,"identity",u,false);
    }
    private static Timestamp day(String date){
        return Timestamp.from(LocalDate.parse(date).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant());
    }
    private static final String RELATIONS="""
        (SELECT identity_id,employee_id,added_at,source_type kind FROM crm_wecom_relation
         WHERE tenant_id=:tenant AND scope_key=:source AND active=1 AND source_type IN ('DIRECTORY_SALES','DIRECTORY_OTHER')
         AND employee_id IN (:allowed)
         UNION ALL SELECT identity_id,NULL,dimission_time,'UNASSIGNED' FROM crm_wecom_unassigned
         WHERE tenant_id=:tenant AND resolved IS NULL AND :enterprise=1) r
        """;
    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Result read(Access a,Query q,String identity,String after,long now){
        Head h=head(db,a.tenant(),false);
        if(h==null || now/1000<h.generation() || now/1000>=h.generation()+TTL)
            return new Result(List.of(),null,null,"empty",h==null?"SYNCING":"STALE",h==null?null:h.generation()*1000,
                    now+60000,Map.of(),null,null,null,List.of());
        boolean mine="MINE".equals(q.view()), full=visible(a,null,mine);
        var accounts=Arrays.stream(h.accounts()).filter(u->visible(a,u,mine)).collect(Collectors.toMap(Account::key,u->u));
        if(!full && Set.of("UNASSIGNED","OTHER").contains(q.relationState()))throw new AuthorizationDeniedException(READ);
        var params=new HashMap<String,Object>();
        params.put("source",JdbcWecomDeltaStore.hash("directory/"+h.company()));
        params.put("tenant",a.tenant());params.put("enterprise",full?1:0);
        params.put("allowed",accounts.isEmpty()?List.of("-"):accounts.keySet());
        String from=" FROM "+RELATIONS+" JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id WHERE 1=1 ";
        if(identity!=null){from+=" AND i.id=:id";params.put("id",Long.parseLong(identity));}
        if(q.keyword()!=null){from+=" AND LOCATE(:name,i.display_name)>0";params.put("name",q.keyword());}
        if(q.employeeId()!=null){from+=" AND r.employee_id=:employee";params.put("employee",q.employeeId());}
        if(q.addedFrom()!=null){from+=" AND r.kind<>'UNASSIGNED' AND r.added_at>=:start";params.put("start",day(q.addedFrom()));}
        if(q.addedTo()!=null){from+=" AND r.kind<>'UNASSIGNED' AND r.added_at<:end";params.put("end",day(q.addedTo()));}
        from+=switch(q.relationState()){
            case "SALES" -> " AND r.kind='DIRECTORY_SALES'";
            case "OTHER" -> " AND r.kind='DIRECTORY_OTHER'";
            case "UNASSIGNED" -> " AND r.kind='UNASSIGNED'";
            case "ACTIVE","ANY" -> "";
            default -> " AND 1=0";
        };
        long count=sql.queryForObject("SELECT COUNT(DISTINCT i.id)"+from,params,Long.class);
        int offset=after==null?0:Integer.parseInt(after);
        var ids=sql.queryForList("SELECT i.id"+from+" GROUP BY i.id ORDER BY MAX(r.added_at) DESC,i.id DESC LIMIT "+
                q.size()+" OFFSET "+offset,params,Long.class);
        var rows=new ArrayList<Row>();
        if(!ids.isEmpty()){
            params.put("page",ids);
            var intervals=new HashMap<Long,List<Interval>>();
            var profiles=new HashMap<Long,WecomStatus.Profile>();
            sql.query("""
                SELECT i.id,i.display_name,i.avatar_url,i.external_userid,r.employee_id,r.added_at,r.kind,d.ciphertext
                FROM """+" "+RELATIONS+"""
                 JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id
                 LEFT JOIN crm_wecom_relation_detail d ON d.tenant_id=i.tenant_id AND d.identity_id=i.id
                 AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1'
                 WHERE i.id IN (:page) ORDER BY r.added_at DESC,r.employee_id
                """,params,r->{
                long id=r.getLong(1),added=r.getTimestamp(6).getTime();
                var u=accounts.get(r.getString(5));
                String external=r.getString(4);
                boolean copy=identity!=null && right(a,"copy",u,mine);
                profiles.putIfAbsent(id,new WecomStatus.Profile(r.getString(2),r.getString(3),
                        "••••"+external.substring(Math.max(0,external.length()-4)),copy?external:null,copy));
                boolean self=u!=null && u.key().equals(a.self());
                WecomStatus.Follow fields=null;
                if(identity!=null && u!=null && right(a,"notes",u,mine)){
                    var c=JSON.readValue(RecordEnvelope.open(secret,context(a.tenant(),id,u.key(),added/1000),r.getBytes(8)),Contact.class);
                    fields=new WecomStatus.Follow(self,u.label(),right(a,"account",u,mine)?u.uid():null,
                            JdbcWecomReadStore.mask(c.remark()),JdbcWecomReadStore.mask(c.description()),List.of(),
                            c.tags().stream().map(JdbcWecomReadStore::mask).toList(),added,c.channel());
                }
                intervals.computeIfAbsent(id,k->new ArrayList<>()).add(new Interval(self,u==null?"离职待分配":u.label(),
                        added,null,r.getString(7),fields));
            });
            for(Long id:ids){
                var list=intervals.get(id);
                rows.add(new Row(id.toString(),profiles.get(id),null,list,null,
                        list.stream().allMatch(i->i.state().equals("UNASSIGNED"))?"UNASSIGNED":"ACTIVE",
                        null,List.of(),identity==null?List.of():list,h.generation()*1000));
            }
        }
        var employees=accounts.values().stream().filter(u->u.employee()!=null)
                .map(u->new Ref(u.employee(),u.label())).sorted(Comparator.comparing(Ref::name)).toList();
        String next=offset+ids.size()<count?String.valueOf(offset+ids.size()):null;
        var proof=new UUID(0,h.generation());
        var summary=full?JSON.readValue(h.summary(),new tools.jackson.core.type.TypeReference<Map<String,Integer>>(){}):null;
        return new Result(rows,count,next,Long.toString(h.generation()),"READY",h.generation()*1000,
                Math.min(now+900000,(h.generation()+TTL)*1000),Map.of("directory",proof),null,null,null,employees,summary);
    }
    public void recheck(String tenant,Map<String,UUID> proof){
        if(!proof.isEmpty() && proof.get("directory").getLeastSignificantBits()!=db.queryForObject(
                "SELECT generation FROM crm_wecom_directory WHERE tenant_id=?",Long.class,tenant))
            throw new StateConflictException("同步数据已更新，请刷新");
    }
}
