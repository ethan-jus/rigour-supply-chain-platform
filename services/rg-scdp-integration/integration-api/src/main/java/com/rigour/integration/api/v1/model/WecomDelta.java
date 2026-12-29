package com.rigour.integration.api.v1.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import com.rigour.integration.api.v1.model.WecomDelivery.Message;

/** Service-only. Null means unobserved, never a request to clear that field. */
public final class WecomDelta {
    private WecomDelta(){}
    public static final String PATH="/internal/v1/crm/wecom/contact-delta";
    public static final String WRITE="crm:wecom:delta-write";
    public static boolean validFollowTime(long seconds,Instant observedAt){
        return seconds>=1 && seconds<=observedAt.getEpochSecond()+60;
    }
    public static boolean identifier(String s,int max){
        return s!=null && !s.isBlank() && s.length()<=max && s.equals(s.strip()) && s.chars().noneMatch(Character::isISOControl);
    }
    public static boolean avatarAllowed(String url){
        if(!identifier(url,2048))return false;
        try{
            URI uri=URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost()!=null && uri.getRawUserInfo()==null
                    && uri.getPort()==-1 && uri.getRawFragment()==null
                    && Set.of("wx.qlogo.cn","wework.qpic.cn","thirdwx.qlogo.cn","wx.qpic.cn",
                              "mmhead.c2c.wechat.com","mmhead.hk.wechat.com").contains(uri.getHost().toLowerCase(Locale.ROOT));
        }catch(IllegalArgumentException invalid){return false;}
    }
    public record Tag(String id,String group,String name,Integer type){
        public Tag fillFrom(Tag other){
            if(other==null || id==null || !id.equals(other.id) ||
                    type!=null && other.type!=null && !type.equals(other.type))return this;
            return new Tag(id,group==null?other.group:group,name==null?other.name:name,type==null?other.type:type);
        }
        @Override public String toString(){return "[tag]";}
    }
    public record Notes(String remark,String description,List<String> mobiles,List<Tag> tags,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Integer addWay){
        public Notes(String remark,String description,List<String> mobiles,List<Tag> tags){
            this(remark,description,mobiles,tags,null);
        }
        @Override public String toString(){return "[private relationship]";}
    }
    public record CustomerFactV2(String externalUserId,String displayName,String avatarUrl,
                                 Instant addedAt,Notes notes){
        public int presence(){
            return (displayName!=null?1:0)|(avatarUrl!=null?2:0)|(notes.remark()!=null?4:0)
                    |(notes.description()!=null?8:0)|(notes.mobiles()!=null?16:0)|(notes.tags()!=null?32:0)
                    |(notes.addWay()!=null?64:0);
        }
        @Override public String toString(){return "[customer]";}
    }
    public record Command(Message message,UUID originId,UUID refreshId,String employeeName,long employeeSequence,
                          long observationVersion,Instant observedAt,int presence,String basis,CustomerFactV2 fact){
        @Override public String toString(){return "[protected delta]";}
    }
    public record Ack(UUID eventId,UUID refreshId,String result,long revision){}
}
