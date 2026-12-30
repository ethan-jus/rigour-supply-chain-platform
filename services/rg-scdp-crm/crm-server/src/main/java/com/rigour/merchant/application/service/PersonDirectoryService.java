package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PersonDirectory.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.PersonDirectoryStore.*;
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
public class PersonDirectoryService {
    private final StorePoolService pools;
    private final PersonDirectoryStore store;
    private final CrmEmployeeClient employees;
    private final Clock clock;
    private final boolean enabled;
    private final String key;

    public PersonDirectoryService(StorePoolService pools, PersonDirectoryStore store,
            CrmEmployeeClient employees, Clock clock,
            @Value("${crm.person-directory.read-enabled:false}") boolean enabled,
            @Value("${CRM_PERSON_CURSOR_KEY:}") String key) {
        this.pools=pools; this.store=store; this.employees=employees; this.clock=clock;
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
    static Query normalize(Query q) {
        if(q==null) throw invalid();
        int size=q.size()==null?20:q.size();
        String view=Objects.requireNonNullElse(q.view(),"MINE");
        if(!DirectoryPaging.valid(q.page(),size,q.cursor()) || !Set.of("MINE","TEAM","ALL").contains(view)
                || q.cityCode()!=null && !q.cityCode().matches("[0-9]{6}")
                || q.channel()!=null && !Set.of("PHONE","EMAIL","WECOM","NO_PHONE").contains(q.channel())
                || q.wecomStatus()!=null && !Set.of("SELF","COLLEAGUE","STALE","UNLINKED","ENDED","NONE").contains(q.wecomStatus())
                || q.ownershipState()!=null && !Set.of("PUBLIC","PRIVATE_ACTIVE","PRIVATE_EXPIRED").contains(q.ownershipState())
                || q.cooperationStatus()!=null && !Set.of("COOPERATED","NEVER").contains(q.cooperationStatus())) throw invalid();
        return new Query(view,clean(q.keyword(),64),q.cityCode(),id(q.ownerEmployeeId()),clean(q.role(),50),
                q.channel(),q.wecomStatus(),q.cursor(),size,q.ownershipState(),q.cooperationStatus(),
                Boolean.TRUE.equals(q.primaryOnly())?Boolean.TRUE:null,q.page());
    }

    private StoreScope scope(CallerIdentity actor, String action, StoreScope page) {
        var s=pools.scope(action);
        var a=s.access();
        require(actor.tenantId().toString().equals(a.tenantId()) && actor.userId().toString().equals(a.userId())
                && action.equals(a.action()) && a.permissions().contains(action) && !a.grants().isEmpty()
                && (!a.personalLimitEnabled() || !a.personalAreas().isEmpty()));
        if(page!=null) require(a.version()==page.access().version()
                && Objects.equals(a.employeeId(),page.access().employeeId())
                && Objects.equals(a.employeeCode(),page.access().employeeCode())
                && s.catalog().version().equals(page.catalog().version()));
        return s;
    }
    private Rights rights(CallerIdentity actor, String view) {
        var page=scope(actor,READ,null);
        String action=StorePoolService.action(view);
        require(page.access().permissions().contains(action));
        var base=scope(actor,action,page);
        if("MINE".equals(view)) require(base.access().employeeId()!=null);
        StoreScope status=null;
        if(page.access().permissions().contains(STATUS)) {
            try { status=scope(actor,STATUS,page); }
            catch(AuthorizationDeniedException denied) { /* Optional capability. */ }
        }
        return new Rights(page,base,status);
    }

    private static void append(MessageDigest hash, Object value) {
        String s=Objects.toString(value,"");
        hash.update((s.length()+":"+s).getBytes(StandardCharsets.UTF_8));
    }
    private static String binding(CallerIdentity actor, Rights r, Query q, String detail) {
        try {
            var h=MessageDigest.getInstance("SHA-256");
            for(var v:new Object[]{actor.tenantId(), actor.userId(), actor.sessionId(),actor.tenantPolicyVersion(),
                    q.view(),q.keyword(),q.cityCode(),q.ownerEmployeeId(),q.role(),q.channel(),q.wecomStatus(),
                    q.ownershipState(),q.cooperationStatus(),q.primaryOnly(),q.size(),detail})
                append(h,v);
            for(var s:Arrays.asList(r.person(),r.view(),r.status())) {
                if(s==null) continue;
                var a=s.access();
                for(var v:List.of(a.action(),a.version(),s.catalog().version(),a.personalLimitEnabled()))
                    append(h,v);
                append(h,a.employeeId()); append(h,a.employeeCode());
                a.personalAreas().stream().map(Object::toString).sorted().forEach(v->append(h,v));
                a.grants().stream().map(Object::toString).sorted().forEach(v->append(h,v));
                new TreeMap<>(s.departmentMembers()).forEach((k,v)->{append(h,k);v.stream().sorted().forEach(x->append(h,x));});
            }
            return "crm-person-v1/"+HexFormat.of().formatHex(h.digest());
        } catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private Window decode(String token,String domain,long now) {
        if(token==null) return new Window(Long.MAX_VALUE,Long.MAX_VALUE,null,now+180000);
        try {
            var parts=new String(RecordEnvelope.open(key,domain,Base64.getUrlDecoder().decode(token)),
                    StandardCharsets.UTF_8).split(":");
            long expiry=Long.parseLong(parts[3]);
            if(expiry>now) return new Window(Long.parseLong(parts[0]),Long.parseLong(parts[1]),parts[2],expiry);
        } catch(RuntimeException ignored) { /* Do not log opaque tokens. */ }
        throw expired();
    }
    private String encode(Result data, String domain, long expiry) {
        if(data.next()==null) return null;
        String token=data.upper()+":"+data.next()+":"+data.revision()+":"+expiry;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                RecordEnvelope.seal(key,domain,token.getBytes(StandardCharsets.UTF_8)));
    }

    public Page read(Query input, String detail) {
        var actor=AuthorizationContext.requireCurrent();
        boolean ok=false;
        try {
            require(AuthorizationContext.hasPermission(READ) && enabled && !key.isBlank() && "TENANT".equals(actor.principalScope())
                    && actor.userId()!=null && actor.tenantId()!=null);
            Query q=normalize(input);
            id(detail);
            if(detail!=null && q.page()!=null) throw invalid();
            var access=rights(actor,q.view());
            String domain=binding(actor,access,q,detail);
            long now=clock.millis();
            var window=decode(q.cursor(),domain,now);
            var data=store.read(access,q,detail,window,now);
            if(!"ALL".equals(q.view()) && window.revision()!=null && !window.revision().equals(data.revision())) throw expired();
            if(detail!=null && data.items().isEmpty()) throw new AuthorizationDeniedException(READ);
            var codes=java.util.stream.Stream.concat(
                    data.items().stream().flatMap(p->p.stores().stream()).map(Shop::ownerDisplayName),
                    data.owners().stream().map(Option::label))
                    .filter(Objects::nonNull).distinct().toList();
            String tenant=access.person().access().tenantId();
            Map<String,String> names=codes.isEmpty()?Map.of():employees.names(tenant,codes);
            var people=data.items().stream().map(p->new Person(p.contactId(),p.name(),p.contactUpdatedAt(),
                    p.channels(),p.maskedPhone(),p.phoneState(),p.visibleStoreCount(),p.stores().stream()
                    .map(s->new Shop(s.storeId(),s.storeName(),s.city(),s.roles(),s.primary(),
                            s.ownerDisplayName()==null?null:names.get(s.ownerDisplayName()),s.wecomState(),s.changes(),
                            s.ownershipState(),s.cooperationStatus(),s.lastVisitAt()))
                    .toList(),p.wecomState(),p.methods())).toList();
            require(domain.equals(binding(actor,rights(actor,q.view()),q,detail)));
            store.recheck(tenant,data.batches());
            long asOf=clock.millis();
            long until=Math.min(data.lease(),now+60000);
            if(asOf>=until || asOf>=window.expiry()) throw expired();
            var page=new Page(people,data.total(),"PERSON",asOf,q.page()==null?encode(data,domain,window.expiry()):null,
                    data.status(),new Capabilities(data.email(),"READY".equals(data.status())),until,data.cities(),
                    data.owners().stream().filter(o->names.get(o.label())!=null)
                            .map(o->new Option(o.id(),names.get(o.label()))).toList(),
                    data.roles(),data.stats());
            ok=true;
            return page;
        } finally {
            LoggerFactory.getLogger(PersonDirectoryService.class).info("crm-person tenant={} actor={} contact={} result={}",
                    actor.tenantId(),actor.userId(),detail!=null && detail.matches("[1-9][0-9]{0,18}")?detail:"-",
                    ok?"OK":"DENIED");
        }
    }
}
