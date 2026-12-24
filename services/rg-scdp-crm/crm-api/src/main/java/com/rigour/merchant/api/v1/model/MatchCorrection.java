package com.rigour.merchant.api.v1.model;

import java.util.*;

public final class MatchCorrection {
    private MatchCorrection(){}
    public static final String PATH="/api/v1/crm/matches/corrections", PREVIEW="crm:match:correct-preview",
            WRITE="crm:match:correct", REPLAY="crm:match:correct-replay",
            SALES="/internal/v1/sales/matches/effects", RECEIVE="sales:match:effect-receive",
            KEY="CRM_MATCH_EFFECT_KEY", CLIENT="rigour-merchant-crm-service";
    public enum Kind { STORE, BRANCH, PERSON, TIME }
    public record Subject(String decision,String store,String person,String label,long started,String version,
                          UUID latest,String state,long statusVersion,boolean successor,boolean reversible,Kind kind,Long fromMs,Long untilMs,boolean referral){}
    public record Change(UUID requestId,String decision,String store,String version,Kind kind,String targetStore,
                         String targetPerson,long fromMs,Long untilMs,UUID reverse,String reason){
        @Override public String toString(){return "[match correction]";}
    }
    public record Commit(Change change,UUID token){}
    public record Replay(String store,String decision,UUID correction,long version,String reason){
        @Override public String toString(){return "[effect replay]";}
    }
    public record Preview(UUID token,long expires,String version,long fromMs,Long untilMs,int relations,int documents,
                          int summaries,boolean successor,String digest,boolean referred,String targetLabel){}
    public record Result(UUID id,long revision,String state){}
    public record Effect(String tenant,String stream,UUID id,long revision,String target,String source,
                         String oldStore,String newStore,String oldPerson,String newPerson,long fromMs,long untilMs,
                         String snapshot,int documents,long cents,int ownershipChanges){}
    public record Delivery(Effect effect,UUID lease,long deadline){}
    public static String path(String target){return switch(target){
        case "SALES"->SALES;
        case "CRM"->"/internal/v1/crm/matches/effects";
        default->throw new IllegalArgumentException("未知补偿目标");
    };}
}
