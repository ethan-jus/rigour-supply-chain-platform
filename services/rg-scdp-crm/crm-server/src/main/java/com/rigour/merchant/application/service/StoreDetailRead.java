package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.Visit;
import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.shared.context.AuthorizationDeniedException;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import tools.jackson.databind.ObjectMapper;

/** Request-local. Each probe gets fresh IAM decisions and an independent read-only SQL snapshot. */
final class StoreDetailRead {
    private final StorePoolStore store;
    private final Function<String,StoreScope> resolve;
    private final String id,view;
    private final List<String> actions;
    private final List<StoreScope> scopes;
    private final StorePoolStore.Snapshot first;

    StoreDetailRead(StorePoolStore store,Function<String,StoreScope> resolve,String id,String view,String... extra){
        this(store,resolve,id,view,null,extra);
    }
    private StoreDetailRead(StorePoolStore store,Function<String,StoreScope> resolve,String id,String view,
                            Map<String,StoreScope> initial,String... extra){
        this.store=store;this.resolve=resolve;this.id=id;this.view=view;
        actions=new ArrayList<>(List.of(StorePoolService.action(view)));
        actions.addAll(List.of(extra));
        scopes=resolveAll(initial==null?resolve:initial::get);
        first=store.snapshot(id,view,scopes);
    }
    // Sales passes a store and a visit, not a view. Pin every candidate to the same
    // history decision. TEAM uses the private page gate and the team's data grant.
    static StoreDetailRead evidence(StorePoolStore store,Function<String,StoreScope> resolve,String id){
        String historyAction="crm:store:history-read";
        var history=resolve.apply(historyAction);
        var permissions=history.access().permissions();
        require(historyAction.equals(history.access().action()) && permissions.contains(historyAction)
                && !history.access().grants().isEmpty());
        for(String view:List.of("ALL","TEAM","MINE")){
            String page=StorePoolService.action(view);
            String gate="ALL".equals(view)?"crm:store:manage":"crm:pool:private-read";
            if(!permissions.contains(page) || !permissions.contains(gate))continue;
            String[] extra="ALL".equals(view)?new String[]{gate,historyAction}:new String[]{historyAction};
            var candidate=new HashMap<String,StoreScope>();
            candidate.put(historyAction,history);
            try {
                candidate.put(page,resolve.apply(page));
                if("ALL".equals(view))candidate.put(gate,resolve.apply(gate));
            } catch(AuthorizationDeniedException unavailable){
                continue;
            }
            for(var scope:candidate.values()){
                samePrincipal(history,scope);
                require(scope.access().permissions().containsAll(List.of(page,gate,historyAction)));
            }
            try {
                return new StoreDetailRead(store,resolve,id,view,candidate,extra);
            } catch(AuthorizationDeniedException outsideScope){
                // Only a denied initial probe permits trying the next eligible view.
            }
        }
        throw new AuthorizationDeniedException("store-not-visible");
    }
    private static void require(boolean allowed){
        if(!allowed)throw new AuthorizationDeniedException("store-not-visible");
    }
    private List<StoreScope> resolveAll(Function<String,StoreScope> lookup){
        var all=new ArrayList<StoreScope>();
        for(String action:actions){
            var scope=lookup.apply(action);
            var a=scope.access();
            require(action.equals(a.action()) && a.permissions().contains(action) && !a.grants().isEmpty());
            if("TEAM".equals(view))require(a.permissions().contains("crm:pool:private-read"));
            if("MINE".equals(view))require(a.employeeId()!=null);
            if(!all.isEmpty())samePrincipal(all.getFirst(),scope);
            all.add(scope);
        }
        return all;
    }
    private static void samePrincipal(StoreScope left,StoreScope right){
        var a=left.access();var b=right.access();
        require(a.tenantId().equals(b.tenantId()) && a.userId().equals(b.userId()) &&
                Objects.equals(a.employeeId(),b.employeeId()) && Objects.equals(a.employeeCode(),b.employeeCode()) &&
                a.version()==b.version() && left.catalog().version().equals(right.catalog().version()));
    }
    void confirm(){
        var current=resolveAll(resolve);
        for(int i=0;i<scopes.size();i++){
            var a=scopes.get(i);var b=current.get(i);
            samePrincipal(a,b);
            require(a.access().equals(b.access()) && a.departmentMembers().equals(b.departmentMembers()));
        }
        require(first.equals(store.snapshot(id,view,current)));
    }
    <T> T read(Function<StoreScope,T> query){
        T result=query.apply(scopes.getLast());
        confirm();
        return result;
    }
    private static boolean nationwide(StoreScope s){
        return !s.access().personalLimitEnabled() && s.access().grants().stream()
                .anyMatch(g->g.national() && "ALL".equals(g.ownerScope()));
    }
    private boolean coversOwner(StoreScope s){
        var a=s.access();
        if(a.employeeId()==null || a.employeeCode()==null || !a.employeeId().equals(first.ownerEmployeeId()))return false;
        if(a.personalLimitEnabled() && !s.inside(first.areaCode(),a.personalAreas()))return false;
        return a.grants().stream().anyMatch(g->(g.national() || s.inside(first.areaCode(),g.areas())) &&
                switch(g.ownerScope()){
                    case "ALL","SELF" -> true;
                    case "DEPARTMENT" -> g.departmentIds().stream().anyMatch(d->s.departmentMembers()
                            .getOrDefault(d+":"+g.descendants(),List.of()).contains(a.employeeCode()));
                    default -> false;
                });
    }
    private boolean allowsJump(){
        var base=scopes.getFirst();
        if(!Set.of("MINE","ALL").contains(view))return false;
        boolean all="ALL".equals(view);
        if(all && !nationwide(base))return false;
        var needed=new ArrayList<>(List.of("crm:store:wecom-status","crm:store:wecom-identity","crm:wecom-customer:read"));
        if(all)needed.add("crm:store:manage");
        if(!base.access().permissions().containsAll(needed))return false;
        try{
            for(String action:needed){
                var s=resolve.apply(action);
                samePrincipal(base,s);
                if(!action.equals(s.access().action()) || !s.access().permissions().contains(action)
                        || (all ? !nationwide(s) : !coversOwner(s)))return false;
            }
            return true;
        } catch(AuthorizationDeniedException denied){return false;}
    }
    StoreProfile profile(){
        boolean jump=allowsJump();
        confirm();
        String missing="NOT_RECORDED";
        return new StoreProfile(first.storeId(),first.masterRevision(),first.summaryRevision(),first.currentOwnershipId(),
                first.ownershipRevision(),scopes.getFirst().access().version(),view,Instant.now(),first.adminAreaVersion(),
                first.regionCode(),first.startedAt(),limited(view)?null:first.departmentIdAtStart(),
                null,null,null,null,null,null,Map.of("currentDepartmentName",missing,"approvedBranchAlias",missing,
                    "coordinateVerification",missing,"adminEffectiveAt",missing,"regionVersion",missing,"regionEffectiveAt",missing),jump);
    }
    static boolean limited(String view){return "PUBLIC".equals(view)||"COOPERATED".equals(view);}
    static List<Visit> visits(List<Visit> rows,String view){
        if(!limited(view))return rows;
        return rows.stream().map(v->new Visit(null,null,null,null,v.status(),day(v.visitedAt()),null,null,
                null,null,(Long)null,null,null,null,null,null,null,null)).toList();
    }
    private static Instant day(Instant at){
        var zone=ZoneId.of("Asia/Shanghai");
        return at==null?null:at.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
    }
    static Ownership ownership(Ownership o,String view){
        return limited(view)?new Ownership(null,null,o.acquireType(),null,o.startedAt(),o.endedAt(),null,null):o;
    }
    static Event event(Event e,String view){
        if(limited(view))return new Event(null,e.type(),null,day(e.occurredAt()),null,null,null);
        return new Event(e.id(),e.type(),e.actorUserId(),e.occurredAt(),safe(e.beforeData()),safe(e.afterData()),null);
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Map<String,Set<String>> VALUES=Map.of(
            "businessStatus",Set.of("UNKNOWN","OPEN","TEMP_CLOSED","CLOSED"),
            "coordinateSystem",Set.of("GCJ02","WGS84","BD09","GCJ-02","WGS-84"),
            "recordStatus",Set.of("ACTIVE","ARCHIVED","DELETED"),
            "poolType",Set.of("PUBLIC","PRIVATE"));
    private static String safe(String raw){
        if(raw==null)return null;
        try{
            var data=JSON.readTree(raw);
            var allowed=new TreeMap<String,String>();
            for(var entry:VALUES.entrySet()){
                var value=data.path(entry.getKey());
                if(value.isString() && entry.getValue().contains(value.asString()))allowed.put(entry.getKey(),value.asString());
            }
            return allowed.isEmpty()?null:JSON.writeValueAsString(allowed);
        }catch(tools.jackson.core.JacksonException invalid){return null;}
    }
}
