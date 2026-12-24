package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.ReviewCase.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.PersonLinkStore.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
public class ReviewCaseService {
    private final ReviewCaseStore store;
    private final StoreMatchStore audits;
    private final PersonLinkService people;
    private final StorePoolService pools;
    private final Set<String> sourceFlags;
    public ReviewCaseService(ReviewCaseStore store,StoreMatchStore audits,PersonLinkService people,StorePoolService pools,
            @org.springframework.beans.factory.annotation.Value("${crm.match.actions:}") Set<String> sourceFlags){
        this.pools=pools;this.sourceFlags=sourceFlags;
        this.store=store;this.audits=audits;this.people=people;
    }
    private static void require(boolean ok){if(!ok)throw new RequestValidationException("请核对操作、门店和核实依据");}
    private <T> T audit(String action,UUID id,Supplier<T> work){
        var a=AuthorizationContext.requireCurrent();
        if(!"TENANT".equals(a.principalScope()) || a.tenantId()==null || a.userId()==null)throw new AuthorizationDeniedException(action);
        try{
            if(!AuthorizationContext.hasPermission(action))throw new AuthorizationDeniedException(action);
            var result=work.get();
            audits.audit(a.tenantId(),a.userId(),action,id,"OK");
            return result;
        }catch(RuntimeException e){
            audits.audit(a.tenantId(),a.userId(),action,id,"DENIED");
            throw e;
        }
    }
    private static boolean number(String id){return id!=null && id.matches("[1-9][0-9]{0,18}")
            && (id.length()<19 || id.compareTo("9223372036854775807")<=0);}
    private Page read(String view,String storeId,String city,String state,int page,int size,boolean export){
        require((storeId==null || number(storeId)) && (city==null || city.matches("[0-9]{6}"))
                && Set.of("ACTIVE","ALL","CONFIRMED","PENDING","EXCLUDED","OPERATIONS").contains(state)
                && page>0 && page<=5000 && size>0 && size<=100);
        var scopes=export?new String[]{READ,EXPORT}:new String[]{READ};
        return store.list(people.rights(storeId,view,scopes),storeId,city,state,page,size,export);
    }
    private Page sources(String city,int page,int size,boolean export){
        require(city!=null && city.matches("[0-9]{6}") && page>0 && page<=5000 && Set.of(20,50,100).contains(size));
        var a=AuthorizationContext.requireCurrent();
        if(!sourceFlags.contains(a.tenantId()+"/"+city+"/DINGHUOBAO/read"))throw new AuthorizationDeniedException(READ);
        var scopes=new ArrayList<StoreScope>();
        var actions=new ArrayList<>(List.of("crm:match:read","crm:store:library-read",READ));
        if(export)actions.add(EXPORT);
        for(String action:actions){
            var s=pools.scope(action);
            var p=s.access();
            if(!action.equals(p.action()) || !a.tenantId().toString().equals(p.tenantId())
                    || !a.userId().toString().equals(p.userId()) || p.employeeId()==null
                    || !scopes.isEmpty() && (scopes.getFirst().access().version()!=p.version()
                        || !scopes.getFirst().access().employeeId().equals(p.employeeId())
                        || !scopes.getFirst().catalog().version().equals(s.catalog().version())))
                throw new AuthorizationDeniedException(READ);
            scopes.add(s);
        }
        return store.sources(scopes,city,page,size,export);
    }
    public Page list(String view,String storeId,String city,String state,int page,int size){
        return audit(READ,null,()->"SOURCE".equals(view)?sources(city,page,size,false):read(view,storeId,city,state,page,size,false));
    }
    public static String category(String state){
        return switch(state){
            case "CONFIRMED","EXCLUDED","OPERATIONS" -> state;
            case "REPLACED" -> "EXCLUDED";
            default -> "PENDING";
        };
    }
    static String redact(String value){
        if(value==null || value.isBlank() || !Character.isLetter(value.codePointAt(0)))return "***";
        return value.substring(0,value.offsetByCodePoints(0,1))+"***";
    }
    public List<ExportRow> export(String view,String storeId,String city,String state){
        return audit(EXPORT,null,()->("SOURCE".equals(view)?sources(city,1,100,true):read(view,storeId,city,state,1,100,true)).items().stream().map(c->
                new ExportRow(category(c.state()),c.city(),redact(c.name()),redact(c.address()),redact(c.contact()),c.reason(),c.fromMs(),c.untilMs(),c.orders())).toList());
    }
    static void validate(Command c,UUID id,boolean preview){
        require(c!=null && c.requestId()!=null && c.requestId().matches("[A-Za-z0-9_-]{16,64}")
                && c.reason()!=null && !c.reason().isBlank() && c.reason().length()<=500
                && c.items()!=null && !c.items().isEmpty() && c.items().size()<=(id==null?50:1)
                && (c.preview()!=null)==(id==null && !preview));
        var seen=new HashSet<UUID>();
        for(var item:c.items()){
            require(item!=null && item.action()!=null && item.id()!=null && seen.add(item.id())
                    && (id==null || id.equals(item.id())) && item.version()!=null && item.version().matches("[a-f0-9]{64}"));
            var targets=item.targets();
            int size=targets==null?0:targets.size();
            require(switch(item.action()){
                case CHANGE_STORE -> size==1;
                case SPLIT -> size>=2 && size<=10;
                default -> size==0;
            });
            if(size>0)require(new HashSet<>(targets).size()==size && targets.stream().allMatch(ReviewCaseService::number));
            if(item.action()==Action.CONFIRM){
                require(item.role()!=null && !item.role().isBlank() && item.role().length()<=50
                        && (item.name()==null || item.name().length()<=100)
                        && (item.contactId()==null?item.personRevision()==null && item.relationRevision()==null:
                        number(item.contactId()) && item.personRevision()!=null && item.personRevision()>0
                        && item.relationRevision()!=null && item.relationRevision()>0));
            }else require(item.contactId()==null && item.personRevision()==null && item.relationRevision()==null
                    && item.name()==null && item.role()==null);
        }
    }
    private Rights rights(Command c,boolean batch,boolean preview){
        String[] actions=!batch?new String[]{READ,DECIDE}:preview?new String[]{READ,DECIDE,PREVIEW}:new String[]{READ,DECIDE,PREVIEW,BATCH};
        return people.rights(null,c.view(),actions);
    }
    public Preview preview(Command cmd){
        return audit(PREVIEW,null,()->{
            validate(cmd,null,true);
            return store.preview(rights(cmd,true,true),cmd);
        });
    }
    public List<Result> decide(UUID id,Command cmd){
        return audit(id==null?BATCH:DECIDE,id,()->{
            validate(cmd,id,false);
            var rights=rights(cmd,id==null,false);
            var prior=store.replay(rights,cmd);
            if(prior!=null)return prior;
            var plan=store.plan(rights,cmd);
            Map<UUID,Live> live=new HashMap<>();
            for(var step:plan.steps())if(step.link()!=null){
                var link=step.link();
                live.put(step.item().id(),people.authorize(link,new Rights(link.storeId(),rights.view(),rights.writer(),rights.scopes())));
            }
            return store.commit(rights(cmd,id==null,false),cmd,plan,live);
        });
    }
}
