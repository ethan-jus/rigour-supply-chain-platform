package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeConfig.*;
import static com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import com.rigour.integration.application.service.wecom.EventConfig.Route;
import me.chanjar.weixin.common.util.crypto.WxCryptUtil;
import java.util.*;
import java.time.Instant;
import java.io.StringReader;
import javax.xml.stream.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class WecomCallback {
    public record Input(String route,boolean verification,Map<String,String> query,String xml,long deadline) {
        @Override public String toString(){return "[callback]";}
    }
    public record Event(String kind,String change,String user,String external,long time,String source,String digest,boolean uncertain,String stateHash) {
        public Event(String kind,String change,String user,String external,long time,String source,String digest,boolean uncertain){
            this(kind,change,user,external,time,source,digest,uncertain,null);
        }
        @Override public String toString(){return "[event]";}
        public boolean revocation(){return "change_contact".equals(kind) || "change_auth".equals(kind)
                || "cancel_auth".equals(kind) || "change_agent".equals(kind);}
        public boolean supported(){return "change_external_contact".equals(kind) && user!=null && external!=null &&
                Set.of("add_external_contact","edit_external_contact","del_external_contact","del_follow_user",
                       "transfer_fail","add_half_external_contact").contains(change);}
    }
    public record Verified(String echo,Event event){}
    private final Environment env;
    public WecomCallback(Environment env){this.env=env;}

    public Verified verify(Route route,Input input,Instant now){
        var q=input.query();
        String ts=q.get("timestamp"),nonce=q.get("nonce"),mac=q.get("msg_signature");
        if(ts==null || !ts.matches("[0-9]{10}") || Math.abs(now.getEpochSecond()-Long.parseLong(ts))>300
                || nonce==null || !nonce.matches("[a-zA-Z0-9_-]{1,128}") || mac==null || !mac.matches("[0-9a-f]{40}"))
            throw new Failure("INVALID_CALLBACK");
        String cipher=q.get("echostr");
        if(!input.verification()){
            var outer=parse(input.xml());
            identity(route,outer);
            cipher=outer.get("Encrypt");
        }
        if(cipher==null || cipher.length()>65536 || !cipher.matches("[A-Za-z0-9+/]+=*"))throw new Failure("INVALID_CALLBACK");
        String text=decode(route,route.current(),mac,ts,nonce,cipher);
        if(text==null && route.previous()!=null && now.isBefore(route.previousUntil()))
            text=decode(route,route.previous(),mac,ts,nonce,cipher);
        if(text==null || text.isBlank())throw new Failure("INVALID_CALLBACK");
        if(input.verification())return new Verified(text,null);
        var fields=parse(text);
        identity(route,fields);
        if(!"event".equals(fields.get("MsgType")))throw new Failure("INVALID_CALLBACK");
        String kind=fields.get("Event"),change=fields.getOrDefault("ChangeType","unknown");
        if(kind==null || !kind.matches("[A-Za-z_]{1,64}") || !change.matches("[A-Za-z_]{1,64}"))
            throw new Failure("INVALID_CALLBACK");
        String user=fields.get("UserID"),external=fields.get("ExternalUserID");
        String stable=fields.getOrDefault("EventId",fields.get("MsgId"));
        for(String v:new String[]{user,external,stable})if(v!=null && !identifier(v))throw new Failure("INVALID_CALLBACK");
        long at=Long.parseLong(fields.get("CreateTime"));
        if(at<=0 || at>now.getEpochSecond()+300)throw new Failure("INVALID_CALLBACK");
        String digest=hash(fields);
        String source=hash(List.of(route.corpId(),route.agentId(),stable==null?"derived":"official",stable==null?digest:stable));
        return new Verified(null,new Event(kind,change,user,external,at,source,digest,stable==null && !fields.containsKey("Seq"),
                sceneHash(fields.get("State"))));
    }
    static String sceneHash(String state){
        return state!=null && state.matches("[a-zA-Z0-9_-]{24}")?hash(state):null;
    }
    private String decode(Route route,String version,String mac,String ts,String nonce,String cipher){
        try {
            String prefix="WECOM_CALLBACK_"+version+"_";
            String key=env.getRequiredProperty(prefix+"AES_KEY");
            String token=env.getRequiredProperty(prefix+"TOKEN");
            if(key.length()!=43 || token.isBlank())return null;
            return new WxCryptUtil(token,key,route.corpId()).decryptContent(mac,ts,nonce,cipher);
        }catch(RuntimeException rejected){return null;}
    }
    private static void identity(Route r,Map<String,String> values){
        if(!r.corpId().equals(values.get("ToUserName")) ||
                !r.agentId().equals(values.getOrDefault("AgentID",r.agentId())))throw new Failure("INVALID_CALLBACK");
    }
    static Map<String,String> parse(String xml){
        if(xml==null || xml.length()>65536)throw new Failure("INVALID_XML");
        try{
            var f=XMLInputFactory.newFactory();
            f.setProperty(XMLInputFactory.SUPPORT_DTD,false);
            f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
            f.setXMLResolver((publicId,systemId,base,ns)->{throw new XMLStreamException();});
            var reader=f.createXMLStreamReader(new StringReader(xml));
            var fields=new TreeMap<String,String>();
            int depth=0;
            while(reader.hasNext()){
                int t=reader.next();
                if(t==XMLStreamConstants.DTD || t==XMLStreamConstants.ENTITY_REFERENCE)throw new XMLStreamException();
                if(t==XMLStreamConstants.START_ELEMENT){
                    if(reader.getNamespaceURI()!=null || reader.getAttributeCount()!=0)throw new XMLStreamException();
                    String name=reader.getLocalName();
                    if(depth==0 && "xml".equals(name)){depth++;continue;}
                    if(depth!=1 || fields.size()>=96 || fields.put(name,reader.getElementText())!=null)throw new XMLStreamException();
                }else if(t==XMLStreamConstants.END_ELEMENT)depth--;
            }
            reader.close();
            if(depth!=0 || fields.isEmpty())throw new XMLStreamException();
            return fields;
        }catch(XMLStreamException invalid){throw new Failure("INVALID_XML");}
    }
}
