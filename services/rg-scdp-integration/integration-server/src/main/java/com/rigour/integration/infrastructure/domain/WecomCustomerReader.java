package com.rigour.integration.infrastructure.domain;

import static com.rigour.integration.api.v1.model.WecomDelta.*;
import com.rigour.integration.application.service.wecom.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class WecomCustomerReader implements DeltaSync.Source {
    private final HttpWecomSources sources;
    public WecomCustomerReader(HttpWecomSources sources){this.sources=sources;}
    @Override public CustomerFactV2 read(Domain d,String external,String user){
        var api=sources.official(d);
        return pages(external,user,cursor->api.customer(external,cursor));
    }
    private static Failure incomplete(){return new Failure("INCOMPLETE_DETAIL");}
    private static String optional(JsonNode node,String field){
        var n=node.path(field);
        if(n.isMissingNode() || n.isNull())return null;
        if(!n.isString())throw incomplete();
        return n.asString();
    }
    private static List<String> strings(JsonNode node,String field){
        var n=node.path(field);
        if(n.isMissingNode() || n.isNull())return null;
        if(!n.isArray())throw incomplete();
        var list=new ArrayList<String>();
        for(var v:n){
            if(!v.isString() || !identifier(v.asString(),192))throw incomplete();
            list.add(v.asString());
        }
        return List.copyOf(list);
    }
    private static List<Tag> tags(JsonNode row){
        var list=new ArrayList<Tag>();
        var n=row.path("tags");
        if(n.isMissingNode() || n.isNull()){
            var ids=strings(row,"tag_id");
            return ids==null?null:ids.stream().map(id->new Tag(id,null,null,null)).toList();
        }
        if(!n.isArray())throw incomplete();
        for(var v:n){
            var type=v.path("type");
            if(!type.isMissingNode() && !type.isIntegralNumber())throw incomplete();
            String id=optional(v,"tag_id"),name=optional(v,"tag_name");
            if(id==null && name==null)throw incomplete();
            list.add(new Tag(id,optional(v,"group_name"),name,type.isMissingNode()?null:type.asInt()));
        }
        return List.copyOf(list);
    }
    static CustomerFactV2 pages(String external,String user,Function<String,JsonNode> next){
        String cursor="",name=null,avatar=null;
        var cursors=new HashSet<String>();
        var followers=new HashSet<String>();
        CustomerFactV2 result=null;
        do{
            if(!cursors.add(cursor) || cursors.size()>100)throw incomplete();
            JsonNode page=next.apply(cursor);
            var customer=page.path("external_contact");
            var follow=page.path("follow_user");
            if(!page.path("errcode").isIntegralNumber() || page.path("errcode").asInt()!=0 ||
                    !external.equals(optional(customer,"external_userid")) || !follow.isArray() || follow.isEmpty())throw incomplete();
            String label=optional(customer,"name"),url=optional(customer,"avatar");
            if(cursors.size()==1){name=label;avatar=url;}
            else if(!Objects.equals(label,name) || !Objects.equals(url,avatar))throw incomplete();
            for(var row:follow){
                String id=optional(row,"userid");
                if(!identifier(id,192) || !followers.add(ScopeConfig.hash(id)))throw incomplete();
                if(!user.equals(id))continue;
                var at=row.path("createtime");
                if(!at.isIntegralNumber() || at.asLong()<1 || at.asLong()>Instant.now().getEpochSecond())throw incomplete();
                var notes=new Notes(optional(row,"remark"),optional(row,"description"),strings(row,"remark_mobiles"),tags(row));
                result=new CustomerFactV2(external,identifier(name,100)?name:null,avatarAllowed(url)?url:null,
                        Instant.ofEpochSecond(at.asLong()),notes);
            }
            cursor=optional(page,"next_cursor");
            if(cursor!=null && !cursor.isEmpty() && !identifier(cursor,2048))throw incomplete();
        }while(cursor!=null && !cursor.isEmpty());
        if(result==null)throw new Failure("RELATION_UNKNOWN");
        return result;
    }
}
