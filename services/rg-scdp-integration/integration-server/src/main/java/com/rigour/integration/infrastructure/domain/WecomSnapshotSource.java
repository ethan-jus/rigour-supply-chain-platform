package com.rigour.integration.infrastructure.domain;

import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import com.rigour.integration.application.service.wecom.SnapshotJournal.Listing;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class WecomSnapshotSource implements SnapshotSync.Source {
    private final HttpWecomSources sources;
    public WecomSnapshotSource(HttpWecomSources sources){this.sources=sources;}
    @Override public SnapshotSync.Session connect(ScopeConfig.Domain d,String user){
        var api=sources.official(d);
        return new SnapshotSync.Session(){
            public String roster(){
                var r=api.roster();var u=api.user(user);
                if(!r.enabled() || !r.members().contains(user) || !r.visible().contains(user)
                        || !r.followers().contains(user) || !u.active() || !u.inDepartment() || !u.id().equals(user))
                    throw new Failure("REVOKED");
                return ScopeConfig.hash(List.of(new TreeSet<>(r.members()),new TreeSet<>(r.visible()),new TreeSet<>(r.followers())));
            }
            public Listing page(String cursor){return parse(api.customers(user,cursor),user,cursor);}
            public WecomDelta.CustomerFactV2 read(String id){
                return WecomCustomerReader.pages(id,user,cursor->api.customer(id,cursor));
            }
        };
    }
    static Listing parse(JsonNode page,String user,String cursor){
        var rows=page.path("external_contact_list");var next=page.path("next_cursor");
        if(!page.path("errcode").isIntegralNumber() || page.path("errcode").asInt()!=0 || !rows.isArray()
                || rows.size()>100 || !next.isMissingNode() && !next.isString())throw new Failure("BAD_LIST");
        String token=next.isMissingNode()?"":next.asString();
        if(!token.isEmpty() && !WecomDelta.identifier(token,2048))throw new Failure("BAD_CURSOR");
        var ids=new ArrayList<String>();
        for(var row:rows){
            var id=row.path("external_contact").path("external_userid");
            var owner=row.path("follow_info").path("userid");
            if(!id.isString() || !ScopeConfig.identifier(id.asString()) || !owner.isString() || !user.equals(owner.asString()))
                throw new Failure("BAD_LIST");
            ids.add(id.asString());
        }
        return new Listing(cursor,token,List.copyOf(ids));
    }
}
