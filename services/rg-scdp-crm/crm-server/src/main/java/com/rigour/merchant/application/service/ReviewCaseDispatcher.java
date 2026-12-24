package com.rigour.merchant.application.service;

import com.rigour.merchant.application.port.out.ReviewDispatch;
import com.rigour.merchant.application.port.out.ReviewDispatch.*;
import com.rigour.tenant.iam.api.v1.model.ReviewRoute.Query;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class ReviewCaseDispatcher {
    private final ReviewDispatch store;
    private final Directory directory;
    private final Set<String> flags,leads;
    public ReviewCaseDispatcher(ReviewDispatch store,Directory directory,
            @Value("${crm.match.case-actions:}") Set<String> flags,@Value("${crm.match.case-leads:}") Set<String> leads){
        this.store=store;this.directory=directory;this.flags=flags;this.leads=leads;
    }
    private String allowed(Seed s,String code,boolean mine,long until){
        if(code==null || code.isBlank())return null;
        return directory.eligible(new Query(UUID.fromString(s.tenant()),code,s.ownerCode(),s.version(),s.area(),mine,UUID.randomUUID(),until));
    }
    Route route(Seed s,long until){
        if(!s.expired() && !s.conflict()){
            var candidates=s.adders().stream().sorted(Comparator.comparing((Adder a)->!a.id().equals(s.owner()))
                    .thenComparingLong(a->Long.parseLong(a.id()))).toList();
            for(var a:candidates){
                boolean owner=a.id().equals(s.owner());
                if(a.id().equals(allowed(s,a.code(),owner,until)))return new Route(a.id(),owner?"OWNER_ADDER":"ADDER");
            }
            if(s.selection()!=null && s.owner().equals(allowed(s,s.ownerCode(),true,until)))return new Route(s.owner(),"OWNER");
        }
        var prefix=s.tenant()+"/"+s.city()+"/";
        var codes=leads.stream().filter(v->v.startsWith(prefix)).map(v->v.substring(prefix.length())).toList();
        var lead=codes.size()==1?allowed(s,codes.getFirst(),false,until):null;
        // A new store without an original visit still requires the reviewer's own friend.
        if(s.selection()==null && s.adders().stream().noneMatch(a->a.id().equals(lead)))return new Route(null,"OPERATIONS");
        return lead==null?new Route(null,"OPERATIONS"):new Route(lead,"CITY");
    }
    public void dispatch(){
        var tenants=new TreeSet<String>();
        for(var flag:flags)if(flag.endsWith("/dispatch"))tenants.add(flag.split("/")[0]);
        for(var t:tenants)for(boolean children:List.of(false,true)){
            String cursor="";
            while(true){
                var ids=children?store.children(t,cursor):store.pending(t,cursor);
                for(var id:ids){
                    cursor=id.toString();
                    try{
                        var s=children?store.child(t,id):store.load(t,id);
                        if(s==null || !flags.contains(t+"/"+s.city()+"/"+s.source()+"/dispatch"))continue;
                        long until=System.currentTimeMillis()+15000;
                        if(children)store.assignChild(id,s,route(s,until),until);
                        else store.assign(s,route(s,until),until);
                    }catch(RuntimeException unavailable){
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn("核实分派未完成，下一轮重新读取授权");
                    }
                }
                if(ids.size()<100)break;
            }
        }
    }
}
