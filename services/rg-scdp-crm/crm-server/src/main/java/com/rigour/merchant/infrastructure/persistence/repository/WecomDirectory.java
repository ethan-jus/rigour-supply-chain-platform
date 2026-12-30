package com.rigour.merchant.infrastructure.persistence.repository;

import java.util.*;
import tools.jackson.databind.ObjectMapper;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomDeltaStore.hash;

final class WecomDirectory {
    static final ObjectMapper JSON = new ObjectMapper();
    static final long TTL = 10800;
    record Account(String uid,String name,String employee,String code,String department,String team,boolean enabled,Boolean primary) {
        Account(String uid,String name,String employee,String code,String department,String team,boolean enabled){
            this(uid,name,employee,code,department,team,enabled,null);
        }
        String key(){return employee!=null && !Boolean.FALSE.equals(primary)?employee:"wx-"+hash(uid.toLowerCase(Locale.ROOT)).substring(0,48);}
        String label(){return employee==null?name+(enabled?" · 其他账号":" · 已停用"):name+" · "+team;}
    }
    record Contact(String uid,String external,long added,String nickname,String avatar,String remark,
                   List<String> tags,String description,Integer channel){}
    record Handover(String external,String uid,long leftAt){}
    record DepartedStaff(String code,String name,String department,String team,String leaveDate){}
    record Batch(String tenant,String company,long observed,String excludedTestCode,
                 List<Account> accounts,List<Contact> follows,List<Handover> pending,
                 List<DepartedStaff> departedStaff){
        Batch(String tenant,String company,long observed,String excludedTestCode,
              List<Account> accounts,List<Contact> follows,List<Handover> pending){
            this(tenant,company,observed,excludedTestCode,accounts,follows,pending,List.of());
        }
    }
    record Head(long generation,Account[] accounts,String excludedTestCode,String summary,String company){}
    static Head head(org.springframework.jdbc.core.JdbcTemplate db,String tenant,boolean lock){
        return db.query("SELECT generation,roster,excluded_test_code,summary,company FROM crm_wecom_directory WHERE tenant_id=?"
                +(lock?" FOR UPDATE":""),(r,i)->new Head(r.getLong(1),JSON.readValue(r.getString(2),Account[].class),
                        r.getString(3),r.getString(4),r.getString(5)),tenant).stream().findFirst().orElse(null);
    }
    static String context(String t,long id,String emp,long added){return "directory/v1/"+t+"/"+id+"/"+emp+"/"+added;}
}
