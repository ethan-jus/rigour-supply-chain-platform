package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.WecomCustomerStore.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Clock;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class WecomCustomerService {
    private final StorePoolService pools;
    private final WecomCustomerStore store;

    private final Clock clock;
    private final boolean enabled;
    private final String key;

    public WecomCustomerService(StorePoolService pools, WecomCustomerStore store,
            Clock clock,
            @Value("${crm.wecom-customers.read-enabled:false}") boolean enabled,
            @Value("${CRM_WECOM_CUSTOMER_CURSOR_KEY:}") String key) {
        this.pools=pools; this.store=store; this.clock=clock;
        this.enabled=enabled; this.key=key;
    }

    private static void require(boolean ok) {
        if (!ok) throw new AuthorizationDeniedException(READ);
    }
    private static RequestValidationException invalid() {
        return new RequestValidationException("客户查询条件无效");
    }
    private static StateConflictException expired() {
        return new StateConflictException("数据或权限已变化，请重新查询");
    }
    private static String id(String value) {
        if (value==null) return null;
        try {
            if (Long.parseLong(value)>0 && value.matches("[1-9][0-9]{0,18}")) return value;
        } catch (NumberFormatException ignored) { }
        throw invalid();
    }
    private static String clean(String value, int length) {
        if(value==null || value.isEmpty()) return null;
        if(value.isBlank() || value.length()>length || value.chars().anyMatch(Character::isISOControl)) throw invalid();
        return value.strip();
    }
    private static final Set<Integer> ADD_WAYS = Set.of(0,1,2,3,4,5,6,8,9,10,11,12,13,14,15,201,202);

    static Query normalize(Query q) {
        if(q==null) throw invalid();
        String view=Objects.requireNonNullElse(q.view(),"MINE");
        String state=Objects.requireNonNullElse(q.relationState(),"ACTIVE");
        int size=q.size()==null?20:q.size();
        if(!DirectoryPaging.valid(q.page(),size,q.cursor()) || !Set.of("MINE","ALL").contains(view)
                || !Set.of("ACTIVE","ENDED","STALE","ANY","SALES","OTHER","UNASSIGNED","LOST").contains(state)
                || q.linkState()!=null && !Set.of("UNBOUND","NO_STORE","LINKED","PENDING").contains(q.linkState())
                || q.addWay()!=null && !ADD_WAYS.contains(q.addWay())) throw invalid();
        try {
            var start=q.addedFrom()==null?null:java.time.LocalDate.parse(q.addedFrom());
            var end=q.addedTo()==null?null:java.time.LocalDate.parse(q.addedTo());
            if(start!=null && end!=null && !start.isBefore(end)) throw invalid();
            for(var d:Arrays.asList(start,end)) if(d!=null && (d.getYear()<1900 || d.getYear()>9999))throw invalid();
        } catch(java.time.DateTimeException ex){ throw invalid(); }
        return new Query(view,clean(q.keyword(),64),q.linkState(),state,id(q.employeeId()),
                q.addedFrom(),q.addedTo(),q.cursor(),size,clean(q.team(),64),q.addWay(),clean(q.tag(),64),
                id(q.departmentId()),clean(q.handoverUserid(),64),q.page());
    }

    private StoreScope scope(CallerIdentity actor,String action,StoreScope page,boolean all) {
        var s=pools.scope(action);
        var a=s.access();
        require(actor.tenantId().toString().equals(a.tenantId()) && actor.userId().toString().equals(a.userId())
                && action.equals(a.action()) && a.permissions().contains(action)
                && (!a.personalLimitEnabled() || !a.personalAreas().isEmpty())
                && (!all || !a.personalLimitEnabled()) && a.grants().stream().anyMatch(g->
                    all ? g.national() && ("ALL".equals(g.ownerScope()) || store.directory() && "DEPARTMENT".equals(g.ownerScope())) :
                    (g.national() || g.areas().stream().anyMatch(area->s.catalog().version().equals(area.version())
                        && s.nodes().containsKey(area.code()))) && switch(g.ownerScope()){
                        case "ALL","SELF" -> true;
                        case "DEPARTMENT" -> a.employeeCode()!=null && g.departmentIds().stream().anyMatch(d->
                            s.departmentMembers().getOrDefault(d+":"+g.descendants(),List.of()).contains(a.employeeCode()));
                        default -> false;
                    }));
        if(page!=null) require(a.version()==page.access().version()
                && Objects.equals(a.employeeId(),page.access().employeeId())
                && Objects.equals(a.employeeCode(),page.access().employeeCode())
                && s.catalog().version().equals(page.catalog().version()));
        return s;
    }

    private Access rights(CallerIdentity actor,Query q){
        boolean all="ALL".equals(q.view());
        var page=scope(actor,READ,null,all);
        var base=scope(actor,all?"crm:store:library-read":"crm:pool:private-read",page,all);
        if(!all) require(page.access().employeeId()!=null && page.access().employeeCode()!=null
                && (q.employeeId()==null || q.employeeId().equals(page.access().employeeId())));
        var grants=new TreeMap<String,StoreScope>();
        for(String name:List.of("status","identity","notes","account","copy","person")){
            String action=name.equals("person")?"crm:person:read":"crm:store:wecom-"+name;
            if(page.access().permissions().contains(action)){
                try { grants.put(name,scope(actor,action,page,all)); }
                catch(AuthorizationDeniedException denied){ /* Omit inaccessible fields. */ }
            }
        }
        require(grants.keySet().containsAll(Set.of("status","identity")));
        require(q.linkState()==null || grants.containsKey("person"));
        require((q.tag()==null && q.addWay()==null) || grants.containsKey("notes"));
        return new Access(page,base,Collections.unmodifiableMap(grants));
    }
    private static void append(MessageDigest hash, Object value) {
        String s=Objects.toString(value,"");
        hash.update((s.length()+":"+s).getBytes(StandardCharsets.UTF_8));
    }
    private static String binding(CallerIdentity actor, Access r, Query q, String detail) {
        try {
            var h=MessageDigest.getInstance("SHA-256");
            for(var v:new Object[]{actor.tenantId(), actor.userId(), actor.sessionId(),actor.tenantPolicyVersion(),
                    q.view(),q.keyword(),q.linkState(),q.relationState(),q.employeeId(),q.addedFrom(),q.addedTo(),
                    q.team(),q.addWay(),q.tag(),q.departmentId(),q.handoverUserid(),q.size(),detail})
                append(h,v);
            var scopes=new ArrayList<>(List.of(r.page(),r.base()));
            scopes.addAll(r.rights().values());
            for(var s:scopes) {
                    var a=s.access();
                for(var v:List.of(a.action(),a.version(),s.catalog().version(),a.personalLimitEnabled()))
                    append(h,v);
                append(h,a.employeeId()); append(h,a.employeeCode());
                a.personalAreas().stream().map(Object::toString).sorted().forEach(v->append(h,v));
                a.grants().stream().map(Object::toString).sorted().forEach(v->append(h,v));
                new TreeMap<>(s.departmentMembers()).forEach((k,v)->{append(h,k);v.stream().sorted().forEach(x->append(h,x));});
            }
            return "wecom-customer-v1/"+HexFormat.of().formatHex(h.digest());
        } catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    boolean supportsPersonalDirectory(){
        return enabled && store.directory() && !key.isBlank();
    }
    public Page read(Query input,String detail){
        var actor=AuthorizationContext.requireCurrent();
        boolean success=false;
        try{
            require(enabled && !key.isBlank() && "TENANT".equals(actor.principalScope())
                    && actor.tenantId()!=null && actor.userId()!=null && AuthorizationContext.hasPermission(READ));
            var q=normalize(input);
            id(detail);
            if(detail!=null && q.page()!=null) throw invalid();
            if(!store.directory() && !Set.of("ACTIVE","ENDED","STALE","ANY").contains(q.relationState())) throw invalid();
            var access=rights(actor,q);
            var domain=binding(actor,access,q,detail);
            long now=clock.millis();
            String after=null,revision=null;
            if(q.cursor()!=null){
                try{
                    var token=new String(RecordEnvelope.open(key,domain,Base64.getUrlDecoder().decode(q.cursor())),
                            StandardCharsets.UTF_8).split(":");
                    if(token.length!=3 || Long.parseLong(token[0])<=now)throw expired();
                    revision=token[1];after=token[2];
                }catch(RuntimeException e){throw expired();}
            }
            var data=store.read(access,q,detail,after,now);
            if((store.directory() || !"ALL".equals(q.view())) && revision!=null && !revision.equals(data.revision()))throw expired();
            if(detail!=null && data.items().isEmpty())throw new AuthorizationDeniedException(READ);
            require(domain.equals(binding(actor,rights(actor,q),q,detail)));
            store.recheck(access.tenant(),data.batches());
            var asOf=clock.millis();
            if(data.expires()<=asOf) throw expired();
            // Incomplete projections cannot publish a total. The list still needs a next-page signal.
            boolean needsCursor=q.page()==null || data.total()==null;
            var next=!needsCursor || data.next()==null?null:Base64.getUrlEncoder().withoutPadding().encodeToString(RecordEnvelope.seal(
                    key,domain,(data.expires()+":"+data.revision()+":"+data.next()).getBytes(StandardCharsets.UTF_8)));
            success=true;
            boolean canTransfer = store.directory() && "ALL".equals(q.view()) && AuthorizationContext.hasPermission(TRANSFER);
            boolean canBroadcast = store.directory() && AuthorizationContext.hasPermission(BROADCAST);
            boolean canGroup = store.directory() && AuthorizationContext.hasPermission(GROUP);
            return new Page(data.items(),data.total(),"IDENTITY",asOf,next,data.status(),data.lastSuccess(),
                    data.expires(),new Capabilities(!store.directory() && access.links(),"ALL".equals(q.view()),
                            access.rights().containsKey("notes"),store.directory() && "ALL".equals(q.view()),
                            canTransfer, canBroadcast, canGroup),
                    data.persons(),data.follows(),data.stores(),data.employees(),data.summary(),store.directory(),
                    data.teams(),data.tags(),data.departments());
        }finally{
            LoggerFactory.getLogger(WecomCustomerService.class).info("wecom-customer tenant={} actor={} identity={} result={}",
                    actor.tenantId(),actor.userId(),detail!=null && detail.matches("[1-9][0-9]{0,18}")?detail:"-",
                    success?"OK":"DENIED");
        }
    }
}
