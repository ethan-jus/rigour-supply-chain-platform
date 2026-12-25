package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.api.v1.model.StoreMatch;
import com.rigour.merchant.application.port.out.PersonLinkStore;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.merchant.application.port.out.StoreMatchStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class PersonLinkService {
    private final PersonLinkStore store;
    private final StorePoolService pools;
    private final PersonLinkStore.Verifier verifier;
    private final StoreMatchStore audits;
    private final Environment env;
    private final ObjectMapper json=new ObjectMapper();
    public PersonLinkService(PersonLinkStore store,StorePoolService pools,PersonLinkStore.Verifier verifier,
                             StoreMatchStore audits,Environment env){
        this.store=store;this.pools=pools;this.verifier=verifier;this.audits=audits;this.env=env;
    }
    private static void require(boolean ok){if(!ok)throw new AuthorizationDeniedException(CONFIRM);}
    private static boolean id(String s){return s!=null && s.matches("[1-9][0-9]{0,18}") && s.length()<=19
            && (s.length()<19 || s.compareTo("9223372036854775807")<=0);}
    private static boolean text(String s,int max){return s!=null && !s.isBlank() && s.length()<=max;}
    private <T> T audit(String action,UUID selection,Supplier<T> operation){
        var a=AuthorizationContext.requireCurrent();
        require(a.tenantId()!=null);
        try{
            T result=operation.get();
            audits.audit(a.tenantId(),a.principalId(),action,selection,"OK");
            return result;
        }catch(RuntimeException denied){
            audits.audit(a.tenantId(),a.principalId(),action,selection,"DENIED");
            throw denied;
        }
    }
    public Receipt receive(Envelope e){
        return audit(ACCEPT,null,()->{
            var a=AuthorizationContext.requireCurrent();
            require("SERVICE".equals(a.principalScope()) && a.permissions().contains(ACCEPT)
                    && UUID.nameUUIDFromBytes(("service:"+WecomScene.SALES).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                    && e!=null && a.tenantId().toString().equals(e.tenant()));
            var key=env.getRequiredProperty(KEY);
            require(valid(PATH,e,key));
            Selection s;
            try{s=json.readValue(e.body(),Selection.class);}
            catch(RuntimeException invalid){throw new RequestValidationException("选择记录无效");}
            require(s!=null && s.id()!=null && s.revision()>0 && s.visit()!=null && e.tenant().equals(s.visit().tenant())
                    && id(s.visit().store()) && id(s.visit().employee()) && id(s.visit().ownership()) && id(s.visit().visit())
                    && s.visit().capture()!=null && text(s.visit().actor(),36) && id(s.identity()) && text(s.scope(),64)
                    && text(s.evidence(),64) && ("SCANS".equals(s.source()) && s.event()!=null || "FRIENDS".equals(s.source()) && s.event()==null));
            return receipt(PATH,e,store.receive(s,StoreMatch.digest(e.body())),0,key);
        });
    }
    Rights rights(String store,String view,String... extra){
        var a=AuthorizationContext.requireCurrent();
        require((id(store) || store==null && List.of(extra).contains("crm:match:case-read")) && "TENANT".equals(a.principalScope()) && a.userId()!=null && AuthorizationContext.hasPermission(CONFIRM));
        var read=switch(Objects.toString(view,"")){
            case "MINE"->"crm:pool:private-read";
            case "TEAM"->"crm:pool:team-read";
            case "ALL"->"crm:store:library-read";
            default->throw new AuthorizationDeniedException(CONFIRM);
        };
        var scopes=new ArrayList<StoreScope>();
        var actions=new ArrayList<>(List.of("MINE".equals(view)?"crm:store:visit-write":"crm:store:manage",CONFIRM,
                read,"crm:store:wecom-status","crm:store:wecom-identity"));
        actions.addAll(List.of(extra));
        for(String action:actions){
            var s=pools.scope(action);
            var p=s.access();
            require(action.equals(p.action()) && a.tenantId().toString().equals(p.tenantId())
                    && a.userId().toString().equals(p.userId()) && p.employeeId()!=null);
            if(!scopes.isEmpty()){
                var base=scopes.getFirst();
                require(p.employeeId().equals(base.access().employeeId()) && p.version()==base.access().version()
                        && s.catalog().version().equals(base.catalog().version()));
            }
            scopes.add(s);
        }
        return new Rights(store,view,scopes.getFirst(),List.copyOf(scopes));
    }
    Rights readRights(String store,String view,String... extra){
        require((id(store) || store==null && List.of(extra).contains("crm:match:case-read"))
                && view!=null && Set.of("MINE","TEAM","ALL").contains(view));
        var actions=new ArrayList<>(List.of(StorePoolService.action(view)));
        actions.addAll(List.of(extra));
        var scopes=readScopes(pools,actions);
        var page=scopes.getFirst();
        if("TEAM".equals(view))require(page.access().permissions().contains("crm:pool:private-read"));
        return new Rights(store,view,page,scopes);
    }

    static List<StoreScope> readScopes(StorePoolService pools,List<String> actions){
        var a=AuthorizationContext.requireCurrent();
        require("TENANT".equals(a.principalScope()) && a.tenantId()!=null && a.userId()!=null);
        var scopes=new ArrayList<StoreScope>();
        for(String action:actions){
            var scope=pools.scope(action);
            var p=scope.access();
            if(!action.equals(p.action()) || !p.permissions().contains(action)
                    || !a.tenantId().toString().equals(p.tenantId()) || !a.userId().toString().equals(p.userId()))
                throw new AuthorizationDeniedException(action);
            if(!scopes.isEmpty())StoreDetailRead.samePrincipal(scopes.getFirst(),scope);
            scopes.add(scope);
        }
        return List.copyOf(scopes);
    }

    public Options list(String storeId,String view,String source,String cursor,String identity){
        return audit("PERSON_OPTIONS",null,()->{
            require("FRIENDS".equals(source) && (cursor==null || id(cursor)) && (identity==null || id(identity))
                    || "VISITS".equals(source) && identity==null && (cursor==null || cursor.matches("[a-f0-9-]{36}")));
            var access=readRights(storeId,view,"crm:store:wecom-status","crm:store:wecom-identity");
            if(access.writer().access().employeeId()==null && (access.mine() || "FRIENDS".equals(source))){
                long now=System.currentTimeMillis();
                return new Options(List.of(),null,now,now+25000,"FRIENDS".equals(source)?
                        "未绑定业务员工，无法查看本人好友":"未绑定业务员工，暂无本人拜访");
            }
            return store.options(access,source,cursor,identity);
        });
    }
    public Confirmed confirm(Command c){
        return audit(CONFIRM,c==null?null:c.selection(),()->{
            var live=authorize(c,null);
            return store.confirm(rights(c.storeId(),c.view()),c,live.check(),live.until());
        });
    }
    PersonLinkStore.Live authorize(Command c,Rights review){
            require(c!=null && id(c.identity()) && c.requestId()!=null && c.requestId().matches("[A-Za-z0-9_-]{16,64}")
                    && c.version()!=null && c.version().matches("[a-f0-9]{64}") && text(c.reason(),500) && text(c.role(),50)
                    && (c.name()==null || c.name().length()<=100) && (c.contactId()==null?
                    c.personRevision()==null && c.relationRevision()==null:
                    id(c.contactId()) && c.personRevision()!=null && c.relationRevision()!=null
                    && c.personRevision()>0 && c.relationRevision()>0));
            var check=store.prepare(review==null?rights(c.storeId(),c.view()):review,c);
            return verify(check);
    }
    PersonLinkStore.Live verify(Check check){
            String key=env.getRequiredProperty(KEY);
            var signed=sign(CHECK,check.tenant(),json.writeValueAsBytes(check),key);
            // No transaction across either the HR recheck or the second IAM scope resolution.
            var ack=verifier.send(signed);
            require(valid(CHECK,signed,ack,key) && "VERIFIED".equals(ack.result())
                    && ack.until()<=check.deadline() && ack.until()>System.currentTimeMillis());
            return new PersonLinkStore.Live(check,ack.until());
    }
}
