package com.rigour.merchant.api.v1.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Internal commands use different signature domains from acknowledgements and write authorizations. */
public final class PersonLink {
    private PersonLink(){}
    public static final String PATH="/internal/v1/crm/matches/selections", ACCEPT="crm:match:selection-receive",
            CHECK="/internal/v1/integration/wecom/person-link/check", VERIFY="integration:wecom:person-check",
            CONFIRM="crm:match:person-confirm", KEY="WECOM_PERSON_LINK_KEY";
    public record Selection(UUID id,long revision,WecomScene.Visit visit,String scope,long generation,
            long binding,String accountHash,String identity,String source,UUID event,long added,String evidence){}
    public record Check(String tenant,String scope,String identityScope,long generation,String employee,
            String accountHash,long binding,String command,UUID nonce,long deadline){}
    public record Envelope(String tenant,byte[] body,String signature){
        @Override public String toString(){return "[signed person link]";}
    }
    public record Receipt(String digest,String result,long until,String signature){}
    public static Envelope sign(String path,String tenant,byte[] body,String key){
        return new Envelope(tenant,body,StoreMatch.mac(key,path+"/"+tenant+"/"+StoreMatch.digest(body)));
    }
    private static boolean equal(String expected,String actual){
        return actual!=null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),actual.getBytes(StandardCharsets.UTF_8));
    }
    public static boolean valid(String path,Envelope e,String key){
        return e!=null && e.body()!=null && e.body().length<=8192 && equal(sign(path,e.tenant(),e.body(),key).signature(),e.signature());
    }
    public static Receipt receipt(String path,Envelope e,String result,long until,String key){
        String digest=StoreMatch.digest(e.body());
        return new Receipt(digest,result,until,StoreMatch.mac(key,"ack/"+path+"/"+e.tenant()+"/"+digest+"/"+result+"/"+until));
    }
    public static boolean valid(String path,Envelope e,Receipt r,String key){
        if(r==null || r.result()==null)return false;
        var expected=receipt(path,e,r.result(),r.until(),key);
        return expected.digest().equals(r.digest()) && equal(expected.signature(),r.signature());
    }
    public record Option(String identity,UUID selection,String nickname,String source,long added,
            String version,boolean linked,String currentContact,String visit){}
    public record Options(List<Option> items,String next,long serverTime,long until,String message){
        public Options(List<Option> items,String next,long serverTime,long until){
            this(items,next,serverTime,until,null);
        }
    }
    public record Command(String requestId,String storeId,String view,String identity,UUID selection,String version,
            String contactId,Long personRevision,Long relationRevision,String name,String role,String reason){
        @Override public String toString(){return "[person decision]";}
    }
    public record Confirmed(String contactId,String status){}
}
