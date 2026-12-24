package com.rigour.integration.api.v1.model;

import java.time.Instant;
import java.util.UUID;

public final class WecomDelivery {
    private WecomDelivery(){}
    public static final String NOTIFY="/internal/v1/crm/wecom/scope-fence";
    public static final String CLIENT="rigour-integration-migration-service";
    public static final String PERMISSION="crm:wecom:fence";
    public static String fenceKey(String corp,String agent,String scope,String identity){
        try{
            var bytes=String.join("\n",corp,agent,scope,identity).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    public record Notice(String tenantId,String scopeKey,long generation,boolean paused){}
    public record Message(WecomScope.Request subject,String scopeKey,UUID eventId,long streamSeq,
                          Instant occurredAt,String changeType,int payloadVersion,String evidence,boolean refresh){
        @Override public String toString(){return "[protected delivery]";}
    }
}
