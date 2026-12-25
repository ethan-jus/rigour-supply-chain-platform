package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.merchant.application.port.out.PersonLinkStore.Rights;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
public class CorrectionService {
    private final CorrectionStore store;
    private final PersonLinkService people;
    private final StoreMatchStore audits;
    public CorrectionService(CorrectionStore store,PersonLinkService people,StoreMatchStore audits){
        this.store=store;this.people=people;this.audits=audits;
    }
    private static void require(boolean ok){if(!ok)throw new RequestValidationException("请核对纠错对象、期间和原因");}
    private static boolean id(String s){return s!=null && s.matches("[1-9][0-9]{0,18}") &&
            (s.length()<19 || s.compareTo("9223372036854775807")<=0);}
    private static boolean text(String s){return s!=null && !s.isBlank() && s.length()<=500;}
    static void validate(Change c){
        require(c!=null && id(c.store()) && c.requestId()!=null && c.kind()!=null && text(c.reason())
                && c.decision()!=null && c.decision().matches("[A-Za-z0-9_-]{16,64}")
                && c.version()!=null && c.version().matches("[a-f0-9]{64}") && c.fromMs()>0
                && c.fromMs()<=System.currentTimeMillis() && (c.untilMs()==null ||
                c.untilMs()>c.fromMs() && c.untilMs()<=System.currentTimeMillis()));
        require(c.reverse()!=null?c.targetStore()==null && c.targetPerson()==null:switch(c.kind()){
            case TIME -> c.targetStore()==null && c.targetPerson()==null;
            case STORE,BRANCH -> id(c.targetStore()) && !c.store().equals(c.targetStore()) && c.targetPerson()==null;
            case PERSON -> id(c.targetPerson()) && c.targetStore()==null;
        });
    }
    private <T>T audit(String action,UUID request,Supplier<T> work){
        var a=AuthorizationContext.requireCurrent();
        if(!"TENANT".equals(a.principalScope()) || a.tenantId()==null || a.userId()==null)throw new AuthorizationDeniedException(action);
        try{
            if(!AuthorizationContext.hasPermission(action))throw new AuthorizationDeniedException(action);
            var result=work.get();
            audits.audit(a.tenantId(),a.userId(),action,request,"OK");
            return result;
        }catch(RuntimeException invalid){
            audits.audit(a.tenantId(),a.userId(),action,request,"DENIED");
            throw invalid;
        }
    }
    private Rights rights(String store,String... extra){
        require(id(store));
        var actions=new ArrayList<>(List.of(PREVIEW));
        actions.addAll(List.of(extra));
        return people.rights(store,"ALL",actions.toArray(String[]::new));
    }
    private Rights original(String storeId,String decision,String... extra){
        var actions=new ArrayList<>(List.of(extra));
        if(store.fromCase(AuthorizationContext.requireCurrent().tenantId().toString(),decision)){
            actions.add("crm:match:case-read");
            actions.add("crm:match:case-decide");
        }
        return rights(storeId,actions.toArray(String[]::new));
    }
    public List<Subject> list(String storeId){return audit(PREVIEW,null,()->store.list(people.readRights(storeId,"ALL",PREVIEW)));}
    public Preview preview(Change c){
        return audit(PREVIEW,c==null?null:c.requestId(),()->{validate(c);return store.preview(original(c.store(),c.decision()),c);});
    }
    public Result commit(Commit cmd){
        var c=cmd==null?null:cmd.change();
        return audit(WRITE,c==null?null:c.requestId(),()->{
            validate(c);require(cmd.token()!=null);
            var a=original(c.store(),c.decision(),WRITE);
            var prior=store.replay(a,cmd);
            if(prior!=null)return prior;
            var live=people.verify(store.prepare(a,cmd));
            return store.commit(original(c.store(),c.decision(),WRITE),cmd,live);
        });
    }
    public Result retry(Replay cmd){
        return audit(REPLAY,cmd==null?null:cmd.correction(),()->{
            require(cmd!=null && cmd.correction()!=null && cmd.version()>0 && cmd.decision()!=null && text(cmd.reason()));
            return store.retry(original(cmd.store(),cmd.decision(),WRITE,REPLAY),cmd);
        });
    }
}
