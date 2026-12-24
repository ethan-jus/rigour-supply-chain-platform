package com.rigour.tenant.iam.api.v1.model;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Only the routing result is returned. A seat never substitutes for an interactive authorization. */
public final class ReviewRoute {
    private ReviewRoute(){}
    public static final String PATH="/internal/v1/iam/supply/review-seat", PERMISSION="iam:supply:review-seat",
            KEY="CRM_MATCH_ROUTE_KEY", CLIENT="rigour-merchant-crm-service";
    public record Query(UUID tenant,String employee,String owner,String version,List<String> area,boolean mine,UUID nonce,long until){}
    public record Request(Query query,String signature){}
    public record Seat(String employee,String signature){}
    private static String sign(Query q,String result,String key){
        try{
            var secret=Base64.getDecoder().decode(key);
            if(secret.length<32)throw new IllegalArgumentException();
            var h=Mac.getInstance("HmacSHA256");
            h.init(new SecretKeySpec(secret,"HmacSHA256"));
            for(var field:List.of(PATH,q.tenant(),q.employee(),q.owner(),q.version(),q.mine(),q.nonce(),q.until(),result,q.area().size()))
                add(h,field.toString());
            q.area().forEach(v->add(h,v));
            return HexFormat.of().formatHex(h.doFinal());
        }catch(GeneralSecurityException e){throw new IllegalStateException("路由签名不可用");}
    }
    private static void add(Mac h,String value){
        var bytes=value.getBytes(StandardCharsets.UTF_8);
        h.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        h.update(bytes);
    }
    private static boolean equal(String expected,String actual){
        return actual!=null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),actual.getBytes(StandardCharsets.UTF_8));
    }
    public static Request request(Query q,String key){return new Request(q,sign(q,"request",key));}
    public static Seat reply(Query q,String employee,String key){return new Seat(employee,sign(q,"seat/"+employee,key));}
    public static boolean valid(Request r,String key){
        return r!=null && r.query()!=null && r.query().until()>System.currentTimeMillis()
                && r.query().until()<=System.currentTimeMillis()+30000 && equal(request(r.query(),key).signature(),r.signature());
    }
    public static boolean valid(Query q,Seat s,String key){
        return s!=null && s.employee()!=null && q.until()>System.currentTimeMillis()
                && equal(reply(q,s.employee(),key).signature(),s.signature());
    }
}
