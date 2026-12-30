package com.rigour.merchant.api.v1.model;

import java.security.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** An immutable, complete city snapshot. Only references, never store decisions, cross this boundary. */
public final class StoreMatch {
    private StoreMatch() {}
    public static final String PATH="/internal/v1/crm/matches/runs", READ="crm:match:read",
            SUBMIT="crm:match:run-submit", CLIENT="rigour-integration-migration-service", RULE="S4-1.1",
            SOURCE="DINGHUOBAO";
    public record Ref(UUID binding,long revision,String payloadHash,String district,long fromMs,long untilMs,
                      long transactionMs,int orders,Double gcjLongitude,Double gcjLatitude,String branch){
        public Ref(UUID binding,long revision,String payloadHash,String district,long fromMs,long untilMs,
                   long transactionMs,int orders,Double gcjLongitude,Double gcjLatitude){
            this(binding,revision,payloadHash,district,fromMs,untilMs,transactionMs,orders,gcjLongitude,gcjLatitude,"");
        }
        public Ref { branch=Objects.requireNonNullElse(branch,""); }
    }
    public record Batch(UUID tenant,UUID run,String source,String city,String areaVersion,long watermark,
                        String rule,List<Ref> refs){
        @Override public String toString(){return "[store match batch]";}
    }
    public record Submission(UUID tenant,byte[] manifest,String digest,String signature){
        @Override public String toString(){return "[signed references]";}
    }
    public record Receipt(UUID run,String digest,int accepted,String signature){}
    public record Candidate(String storeId,String name,String address,List<String> reasons,String version){}
    public record Row(String id,String state,String reason,Long fromMs,Long untilMs,
                      Integer orders,String version,List<Candidate> candidates){}
    public record Page(String rule,String watermark,long total,List<Row> items,String status){
        public Page(String rule,String watermark,long total,List<Row> items){
            this(rule,watermark,total,items,watermark==null?"NO_BATCH":"READY");
        }
    }
    public static String digest(byte[] bytes){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    static String mac(String key,String text){
        try{
            var secret=Base64.getDecoder().decode(key);
            if(secret.length<32)throw new IllegalArgumentException();
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        }catch(GeneralSecurityException invalid){throw new IllegalStateException("MATCH_KEY_INVALID");}
    }
    public static Submission sign(UUID tenant,byte[] manifest,String key){
        String digest=digest(manifest);
        return new Submission(tenant,manifest,digest,mac(key,PATH+"/"+tenant+"/"+digest));
    }
    public static boolean valid(Submission s,String key){
        if(s.signature()==null || !s.signature().matches("[0-9a-f]{64}"))return false;
        var signed=sign(s.tenant(),s.manifest(),key);
        return signed.digest().equals(s.digest()) && MessageDigest.isEqual(HexFormat.of().parseHex(s.signature()),
                HexFormat.of().parseHex(signed.signature()));
    }
    public static Receipt receipt(UUID tenant,UUID run,String digest,int count,String key){
        return new Receipt(run,digest,count,mac(key,"ack/"+tenant+"/"+run+"/"+digest+"/"+count));
    }
}
