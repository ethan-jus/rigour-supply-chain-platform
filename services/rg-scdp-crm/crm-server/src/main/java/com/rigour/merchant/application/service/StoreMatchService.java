package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class StoreMatchService {
    private static final Set<String> MUNICIPALITIES=Set.of("110000","120000","310000","500000");
    private final StoreMatchStore store;
    private final StoreReferenceClient references;
    private final StorePoolService pools;
    private final Environment env;
    private final Set<String> flags;
    private final ObjectMapper json=new ObjectMapper();
    public StoreMatchService(StoreMatchStore store,StoreReferenceClient references,StorePoolService pools,
            Environment env,@Value("${crm.match.actions:}") Set<String> flags){
        this.store=store;this.references=references;this.pools=pools;this.env=env;this.flags=flags;
    }
    private static void require(boolean ok){
        if(!ok)throw new RequestValidationException("请核对门店匹配批次与查询条件");
    }
    private boolean enabled(UUID tenant,String city,String action){
        return flags.contains(tenant+"/"+city+"/"+SOURCE+"/"+action);
    }
    private static boolean coordinate(Double x,int limit){return x!=null && Double.isFinite(x) && Math.abs(x)<=limit;}
    static void validate(Batch b,AdminDivisionCatalog catalog){
        require(b.run()!=null && b.watermark()>0 && RULE.equals(b.rule()) && SOURCE.equals(b.source())
                && catalog.version().equals(b.areaVersion()) && b.city()!=null && b.city().matches("[0-9]{6}")
                && b.refs()!=null && !b.refs().isEmpty() && b.refs().size()<=5000);
        var nodes=new HashMap<String,AdminDivisionCatalog.Node>();
        catalog.nodes().forEach(n->nodes.put(n.code(),n));
        var city=nodes.get(b.city());
        require(city!=null && ("PREFECTURE".equals(city.level()) || MUNICIPALITIES.contains(city.code())
                || "COUNTY".equals(city.level()) && nodes.containsKey(city.parentCode())
                && !MUNICIPALITIES.contains(city.parentCode()) && "PROVINCE".equals(nodes.get(city.parentCode()).level())));
        var ends=new HashMap<UUID,Long>();
        for(var r:b.refs()){
            require(r!=null && r.binding()!=null && r.payloadHash()!=null && r.payloadHash().matches("[0-9a-f]{64}")
                    && r.revision()>=0 && r.fromMs()>=0 && r.fromMs()<=r.transactionMs() && r.transactionMs()<r.untilMs()
                    && r.orders()>=0 && (r.gcjLongitude()==null && r.gcjLatitude()==null ||
                       coordinate(r.gcjLongitude(),180) && coordinate(r.gcjLatitude(),90)));
            require(r.fromMs()>=ends.getOrDefault(r.binding(),0L));
            ends.put(r.binding(),r.untilMs());
            if(r.district()!=null){
                var n=nodes.get(r.district());
                require(n!=null && "COUNTY".equals(n.level()) && (city.code().equals(n.parentCode()) || city.code().equals(n.code())));
            }
        }
    }
    public Receipt run(Submission s){
        var a=AuthorizationContext.requireCurrent();
        UUID run=null;
        try{
            if(!"SERVICE".equals(a.principalScope()) || a.tenantId()==null || !a.permissions().contains(SUBMIT)
                    || !UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                    || s==null || !a.tenantId().equals(s.tenant()) || s.manifest()==null || s.manifest().length>4194304)
                throw new AuthorizationDeniedException(SUBMIT);
            var key=env.getRequiredProperty("CRM_MATCH_BATCH_KEY");
            if(!valid(s,key))throw new AuthorizationDeniedException(SUBMIT);
            Batch b;
            try{b=json.readValue(s.manifest(),Batch.class);}
            catch(RuntimeException invalid){throw new RequestValidationException("批次引用无效");}
            if(b==null || !a.tenantId().equals(b.tenant()) || !enabled(b.tenant(),b.city(),"generate"))
                throw new AuthorizationDeniedException(SUBMIT);
            run=b.run();
            var catalog=references.divisions();
            validate(b,catalog);
            if(!store.completed(b,s.digest())){
                var index=store.index(b,catalog);
                // Each page commits its checkpoint and evidence together. A retry resumes from the last successful page.
                while(store.advance(b,s.digest(),index,catalog)<b.refs().size()){
                    if(!enabled(b.tenant(),b.city(),"generate"))throw new AuthorizationDeniedException(SUBMIT);
                }
            }
            var result=receipt(b.tenant(),run,s.digest(),b.refs().size(),key);
            store.audit(a.tenantId(),a.principalId(),SUBMIT,run,"ACCEPTED");
            return result;
        }catch(RuntimeException ex){
            if(a.tenantId()!=null)store.audit(a.tenantId(),a.principalId(),SUBMIT,run,"DENIED");
            throw ex;
        }
    }
    public Page list(String city,String state,int page,int size){
        var a=AuthorizationContext.requireCurrent();
        try{
            if(!"TENANT".equals(a.principalScope()) || a.tenantId()==null || a.userId()==null
                    || !AuthorizationContext.hasPermission(READ))throw new AuthorizationDeniedException(READ);
            require(city!=null && city.matches("[0-9]{6}") && state!=null &&
                    Set.of("ALL","RECOMMEND","REVIEW","UNMATCHED","STALE","REUSE").contains(state)
                    && page>=1 && page<=5000 && Set.of(20,50,100).contains(size));
            var match=pools.scope(READ);
            var library=pools.scope("crm:store:library-read");
            if(!READ.equals(match.access().action()) || !"crm:store:library-read".equals(library.access().action())
                    || !a.userId().toString().equals(match.access().userId()) || !a.userId().toString().equals(library.access().userId())
                    || match.access().version()!=library.access().version() || match.access().employeeId()==null || !match.access().employeeId().equals(library.access().employeeId())
                    || !a.tenantId().toString().equals(match.access().tenantId()) || !match.access().tenantId().equals(library.access().tenantId())
                    || !match.catalog().version().equals(library.catalog().version()))throw new AuthorizationDeniedException(READ);
            Page result=enabled(a.tenantId(),city,"read")?store.read(match,library,city,state,page,size):new Page(RULE,null,0,List.of());
            store.audit(a.tenantId(),a.userId(),READ,null,"READ");
            return result;
        }catch(RuntimeException ex){
            if(a.tenantId()!=null)store.audit(a.tenantId(),a.principalId(),READ,null,"DENIED");
            throw ex;
        }
    }
}
