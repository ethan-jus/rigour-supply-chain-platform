package com.rigour.merchant.api.v1.model;

import java.util.*;

public final class ReviewCase {
    private ReviewCase(){}
    public static final String PATH="/api/v1/crm/matches/cases", READ="crm:match:case-read",
            DECIDE="crm:match:case-decide", PREVIEW="crm:match:batch-preview",
            BATCH="crm:match:batch-decide", EXPORT="crm:match:case-export";
    public record Card(UUID id,String storeId,String city,String name,String address,String contact,
            String reason,String state,String route,String version,long fromMs,Long untilMs,Integer orders,
            String parent,boolean linked,String role,long expires){}
    public record Metrics(int groups,int delivered,int completed,Long medianMs,Long p90Ms){}
    public record Page(List<Card> items,int total,Metrics metrics,long serverTime,long until,String status){
        public Page(List<Card> items,int total,Metrics metrics,long serverTime,long until){
            this(items,total,metrics,serverTime,until,"READY");
        }
        public static Page empty(String status){
            long now=System.currentTimeMillis();
            return new Page(List.of(),0,new Metrics(0,0,0,null,null),now,now+25000,status);
        }
    }
    public record ExportRow(String category,String city,String name,String address,String contact,String reason,
            long fromMs,Long untilMs,Integer orders){}
    public enum Action { CONFIRM,CHANGE_STORE,SPLIT,NOT_PERSON,DEFER,ESCALATE,CLAIM }
    public record Item(UUID id,String version,Action action,List<String> targets,String contactId,
            Long personRevision,Long relationRevision,String name,String role){
        @Override public String toString(){return "[review item]";}
    }
    public record Command(String view,String requestId,String reason,List<Item> items,UUID preview){
        @Override public String toString(){return "[review decision]";}
    }
    public record Impact(UUID id,String name,String state,Action action,List<String> targets,int changedOrders){}
    public record Preview(UUID key,long expires,List<Impact> impact,String digest){}
    public record Result(UUID id,String state,List<UUID> children){}
}
