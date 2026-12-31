package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.api.v1.model.WecomModels;
import com.rigour.merchant.application.port.out.WecomStoreLinkStore;
import com.rigour.merchant.application.port.out.WecomStoreLinkStore.Rights;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class WecomStoreLinkService {
    private static final String CONFIRM="crm:match:person-confirm";
    private static final String LIBRARY="crm:store:library-read";
    private static final List<String> SELLER=List.of("crm:store:visit-write",LIBRARY,"crm:pool:private-read",
            CONFIRM,"crm:wecom-customer:read","crm:store:wecom-status","crm:store:wecom-identity");
    private static final List<String> REVIEW=List.of("crm:store:manage",LIBRARY,"crm:match:case-read",
            "crm:match:case-decide",CONFIRM,"crm:store:wecom-status","crm:store:wecom-identity");
    private final StorePoolService pools;
    private final WecomStoreLinkStore store;
    private final Clock clock;
    private final boolean enabled;

    public WecomStoreLinkService(StorePoolService pools,WecomStoreLinkStore store,Clock clock,
            @Value("${crm.directory.store-links-enabled:false}") boolean enabled) {
        this.pools=pools;this.store=store;this.clock=clock;this.enabled=enabled;
    }
    private static void require(boolean ok){if(!ok)throw new AuthorizationDeniedException(CONFIRM);}
    private static void validate(boolean ok){if(!ok)throw new RequestValidationException("请核对客户、门店和关联信息");}
    private static void id(String v){
        validate(v!=null && v.matches("[1-9][0-9]{0,18}"));
        try{Long.parseLong(v);}catch(NumberFormatException e){validate(false);}
    }
    private static void request(String key){validate(key!=null && key.matches("[A-Za-z0-9_-]{16,64}"));}
    private static void version(String hash){validate(hash!=null && hash.matches("[a-f0-9]{64}"));}
    private static void text(String value,int limit){
        validate(value!=null && !value.isBlank() && value.length()<=limit && value.codePoints().noneMatch(Character::isISOControl));
    }
    private static void choice(Choice c){
        if(c==null)return;
        id(c.id()); validate(c.relationRevision()>0 && c.personRevision()>0);
    }
    private Rights rights(boolean review){
        require(enabled);
        var actions=review?REVIEW:SELLER;
        for(var action:actions)require(AuthorizationContext.hasPermission(action));
        // All actions must resolve for the same current employee, tenant, policy and area version.
        var scopes=PersonLinkService.readScopes(pools,actions);
        var first=scopes.getFirst();
        require(first.access().employeeId()!=null && first.access().employeeCode()!=null);
        return new Rights(first,scopes);
    }
    public Capability capability(){
        var actions=List.of(LIBRARY);
        var read=PersonLinkService.readScopes(pools,actions).getFirst();
        var grants=read.access().permissions();
        boolean active=enabled && read.access().employeeId()!=null && read.access().employeeCode()!=null;
        return new Capability(enabled,active && grants.containsAll(SELLER),active && grants.containsAll(REVIEW),
                active && store.fresh(read,clock.instant()));
    }
    // Even when a cross-store request has succeeded, private contact details remain owner-only.
    WecomModels.Page includeStoreLinks(StoreScope mine, WecomModels.Page page){
        if(!enabled || !mine.access().permissions().contains(LIBRARY) || !AuthorizationContext.hasPermission(LIBRARY))return page;
        var ids=page.items().stream().filter(WecomModels.Person::linked).map(WecomModels.Person::id).toList();
        var unlinked=mine.access().permissions().containsAll(SELLER) && SELLER.stream().allMatch(AuthorizationContext::hasPermission)
                ?page.items().stream().filter(p->!p.linked()).map(WecomModels.Person::id).toList():List.<String>of();
        if(ids.isEmpty() && unlinked.isEmpty())return page;
        var actions=List.of(LIBRARY);
        var library=PersonLinkService.readScopes(pools,actions).getFirst();
        StoreDetailRead.samePrincipal(mine,library);
        var confirmed=store.confirmed(library,ids);
        var pending=store.pending(library,unlinked);
        var checked=PersonLinkService.readScopes(pools,actions).getFirst();
        StoreDetailRead.samePrincipal(library,checked);
        require(library.access().equals(checked.access()) && library.departmentMembers().equals(checked.departmentMembers()));
        if(confirmed.isEmpty() && pending.isEmpty())return page;
        var result=page.items().stream().map(person->{
            if(!person.linked() && pending.contains(person.id()))
                return new WecomModels.Person(person.id(),person.contactId(),person.name(),false,person.stores(),
                        person.relations(),person.addedOn(),person.official(),true);
            if(!confirmed.containsKey(person.id()))return person;
            var stores=new LinkedHashMap<String,WecomModels.Store>();
            for(var shop:person.stores())stores.put(shop.id(),shop);
            for(var shop:confirmed.get(person.id())){
                var own=stores.get(shop.id());
                stores.put(shop.id(),own==null?shop:
                        new WecomModels.Store(shop.id(),shop.name(),own.role(),own.roles(),shop.address()));
            }
            return new WecomModels.Person(person.id(),person.contactId(),person.name(),person.linked(),
                    List.copyOf(stores.values()),person.relations(),person.addedOn(),person.official());
        }).toList();
        return new WecomModels.Page(page.total(),result,page.nextCursor());
    }
    public Preview preview(Target c){
        validate(c!=null);id(c.identityId());id(c.storeId());
        return store.preview(rights(false),c,clock.instant());
    }
    public Receipt submit(Submit c){
        validate(c!=null);request(c.requestId());id(c.identityId());id(c.storeId());version(c.version());
        validate("DIRECT".equals(c.mode()) || "REVIEW".equals(c.mode()));
        text(c.name(),100);text(c.role(),50);text(c.reason(),500);choice(c.contact());
        validate(c.contact()==null || "DIRECT".equals(c.mode()));
        return store.submit(rights(false),c,clock.instant());
    }
    public Requests requests(boolean review,String cursor,int size,String identityId){
        if(cursor!=null && !cursor.isEmpty())id(cursor);
        if(identityId!=null){validate(!review);id(identityId);}
        validate(size>=1 && size<=50);
        return store.requests(rights(review),review,cursor,size,identityId);
    }
    public Preview review(String id){
        id(id);return store.review(rights(true),id,clock.instant());
    }
    public Receipt decide(String id,Decision c){
        id(id);validate(c!=null && c.approve()!=null);request(c.requestId());text(c.reason(),500);choice(c.contact());
        if(c.approve())version(c.version());
        else validate(c.contact()==null);
        return store.decide(rights(true),id,c,clock.instant());
    }
    public Receipt cancel(String id){
        id(id);return store.cancel(rights(false),id,clock.instant());
    }
}
