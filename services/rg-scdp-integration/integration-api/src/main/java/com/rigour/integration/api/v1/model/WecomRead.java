package com.rigour.integration.api.v1.model;

import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static com.rigour.integration.api.v1.model.WecomSnapshot.hash;

/** A renewal contains all numbered shards in one authenticated envelope. Never usable for writes. */
public final class WecomRead {
    private WecomRead(){}
    public static final String PATH="/internal/v1/crm/wecom/read-grants/renew";
    public static final String PERMISSION="crm:wecom:read-grant-renew";
    public record Employee(String id,String code,String accountHash,String sealedAccount,long binding,
            boolean employed,boolean visible,boolean baseline,long lastFull,long watermark,long high,
            boolean pending,boolean pendingDelete,boolean unresolved,List<String> uncertain){
        @Override public String toString(){return "[employee grant]";}
    }
    public record Part(int number,List<Employee> rows){}
    public record Batch(String tenant,String corp,String agent,String scopeId,String identityScope,long generation,
            UUID verification,long observed,UUID id,long sequence,long issued,long expires,boolean complete,
            int pages,int total,List<Part> parts){
        public String scope(){return WecomDelivery.fenceKey(corp,agent,scopeId,identityScope);}
        public String domain(){return tenant+"/"+scope();}
        @Override public String toString(){return "[read grants]";}
    }
    public record Renewal(Batch batch,String signature){}
    public record Ack(long sequence,String digest,int accepted,String signature){}
    private static byte[] mac(String secret,String data){
        try{
            var key=Base64.getDecoder().decode(secret);
            if(key.length<32)throw new IllegalArgumentException();
            var m=Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key,"HmacSHA256"));
            return m.doFinal(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }catch(Exception invalid){throw new IllegalStateException("GRANT_KEY_INVALID");}
    }
    public static Renewal sign(Batch b,String secret){
        return new Renewal(b,HexFormat.of().formatHex(mac(secret,"request/"+hash(b))));
    }
    public static boolean valid(Renewal r,String secret){
        return r.signature()!=null && r.signature().matches("[a-f0-9]{64}") &&
                MessageDigest.isEqual(HexFormat.of().parseHex(r.signature()),mac(secret,"request/"+hash(r.batch())));
    }
    public static Ack ack(Batch b,String secret){
        String digest=hash(b);
        return new Ack(b.sequence(),digest,b.total(),HexFormat.of().formatHex(mac(secret,"receipt/"+digest)));
    }
    public static String aad(String t,String scope,UUID batch,String employee){
        return hash(List.of("wecom/read",t,scope,batch,employee));
    }
}
