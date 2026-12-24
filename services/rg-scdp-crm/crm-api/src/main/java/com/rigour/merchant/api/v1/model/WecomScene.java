package com.rigour.merchant.api.v1.model;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;

/** Sales is the only issuer of visit contexts. These internal DTOs never go to a device. */
public final class WecomScene {
    private WecomScene(){}
    public static final String SALES="rigour-sales-work-service", PERMISSION="integration:wecom:visit-scene";
    public static final String PATH="/internal/v1/integration/wecom/visit-scene", CRM="/internal/v1/crm/wecom/visit-scene";
    public static final String SHOW="sales:wecom-scene:show", READ="sales:wecom-scene:candidates", CONFIRM="sales:wecom-scene:confirm";
    public record Visit(String tenant,String actor,String employee,String store,String ownership,String visit,
                        UUID capture,long cutoff){}
    public enum Action { CREATE, CURRENT, IMAGE, FRIENDS, SCANS, SELECT, END }
    public record Call(Visit visit,Action action,UUID request,UUID scene,String cursor,String identity,UUID candidate,long deadline){}
    public record Signal(UUID event,String key,long time,long seq,boolean applied){}
    public record Grant(String scope,long generation,long binding,String accountHash,long until){}
    public record Answer(Grant grant,UUID scene,String status,long expires,String image,List<Signal> signals,String next){
        @Override public String toString(){return "[scene]";}
    }
    public record Lookup(Call call,Answer answer){}
    public record Candidate(UUID candidate,String identity,String source,String nickname,long time,String version){
        @Override public String toString(){return "[candidate]";}
    }
    public record Page(List<Candidate> rows,String next,long until){}
    public record Display(UUID scene,String status,long expiresAt,long serverTime,long until,String image,
                          String employeeName,String storeName,int retrySeconds){
        @Override public String toString(){return "[display]";}
    }
    public record Choices(List<Candidate> rows,String next,long serverTime,long until){}
    public record Selection(UUID requestId,String identity,UUID candidate,String version){}
    public record Selected(UUID selectionId){}
    public record Encrypted(byte[] bytes){
        @Override public String toString(){return "[protected visit]";}
    }
    public static String digest(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
