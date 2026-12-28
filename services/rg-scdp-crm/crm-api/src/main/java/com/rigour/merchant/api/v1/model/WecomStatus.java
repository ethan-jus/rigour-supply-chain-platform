package com.rigour.merchant.api.v1.model;

import java.util.List;

public final class WecomStatus {
    private WecomStatus(){}
    public record Query(String view,String storeId,List<String> contacts,List<String> identities,boolean statusOnly){}
    public record Result(long serverTime,long expiresAt,List<Row> items){}
    public record Row(String key,String status,String freshness,Long syncedAt,List<Identity> identities){}
    public record Identity(String id,String status,Long observedAt,String source,Profile profile,List<Follow> followRows){}
    public record Profile(String nickname,String avatarUrl,String displayId,String externalUserId,boolean canCopy){
        @Override public String toString(){return "[profile]";}
    }
    public record Follow(boolean mine,String employeeName,String userid,String remark,String description,
                         List<String> mobiles,List<String> tags,long addedAt,Integer addWay){
        @Override public String toString(){return "[follow]";}
    }
}
