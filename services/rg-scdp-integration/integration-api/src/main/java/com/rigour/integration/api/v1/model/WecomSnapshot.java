package com.rigour.integration.api.v1.model;

import com.rigour.integration.api.v1.model.WecomDelta.CustomerFactV2;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.ObjectMapper;

/** One independently retriable customer per transfer page. No personal fields in receipts. */
public final class WecomSnapshot {
    private WecomSnapshot(){}
    public static final String PATH="/internal/v1/crm/wecom/snapshot/v3/";
    public static final String WRITE="crm:wecom:snapshot-write";
    private static final ObjectMapper JSON=new ObjectMapper();
    public enum Step {BEGIN,PAGE,SEAL,APPLY,STATUS,COMPLETE}
    public record Run(Request subject,UUID id,long epoch,long h0,String employeeName){
        public String scope(){return WecomDelivery.fenceKey(subject.corpId(),subject.agentId(),subject.scopeId(),subject.identityScope());}
        public String tenant(){return subject.tenantId();}
        public String domain(){return tenant()+"/"+scope();}
        public String employee(){return hash(subject.employeeId());}
        @Override public String toString(){return "[snapshot]";}
    }
    public record Prior(String identity,long addedAt){}
    public record Removal(long addedAt,long deletedAt,long sequence,String eventDigest){}
    public record Item(String external,long version,long arrivals,Instant observedAt,CustomerFactV2 fact,Removal removal){
        public String identity(Run run){return hash(List.of(run.subject().identityScope(),external));}
        @Override public String toString(){return "[protected item]";}
    }
    public record Page(int number,String previous,Item item){
        @Override public String toString(){return "[protected page]";}
    }
    public record Seal(int count,String root,long h1,String listDigest){}
    public record Call(Run run,Step step,Page page,Seal seal,int number,long deadline){
        @Override public String toString(){return "[snapshot call]";}
    }
    public record Proof(String runDigest,String identity,long observationVersion,long revision,String result,String appliedDigest){}
    public record Reply(String requestDigest,String state,int count,String root,List<Prior> prior,Proof proof){}
    public record Signed(Reply data,String signature){}
    public static WecomDelta.Command command(Run r,Page p){
        var item=p.item();
        var m=new WecomDelivery.Message(r.subject(),r.scope(),r.id(),r.h0(),item.observedAt(),
                "SNAPSHOT",1,hash(p),false);
        return new WecomDelta.Command(m,r.id(),r.id(),r.employeeName(),r.h0(),item.version(),item.observedAt(),
                item.fact().presence(),"FOLLOW_USER",item.fact());
    }
    public static String hash(Object value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public static String sign(Reply receipt,String key){
        try{
            byte[] bytes=Base64.getDecoder().decode(key);
            if(bytes.length<32)throw new IllegalArgumentException();
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(bytes,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(JSON.writeValueAsBytes(receipt)));
        }catch(Exception invalid){throw new IllegalStateException("SNAPSHOT_SIGNING_UNAVAILABLE");}
    }
    public static Reply verify(Call call,Signed signed,String key){
        if(signed==null || signed.data()==null || signed.signature()==null || !hash(call).equals(signed.data().requestDigest())
                || !MessageDigest.isEqual(sign(signed.data(),key).getBytes(StandardCharsets.US_ASCII),
                        signed.signature().getBytes(StandardCharsets.US_ASCII)))throw new IllegalStateException("INVALID_SNAPSHOT_RECEIPT");
        return signed.data();
    }
}
