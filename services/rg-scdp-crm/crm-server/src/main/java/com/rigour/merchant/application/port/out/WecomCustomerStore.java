package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.WecomCustomer.*;
import com.rigour.merchant.application.service.StoreScope;
import java.util.*;

public interface WecomCustomerStore {
    record Access(StoreScope page, StoreScope base, Map<String,StoreScope> rights) {
        public String tenant(){return page.access().tenantId();}
        public String self(){return page.access().employeeId();}
        public boolean links(){return rights.containsKey("person");}
    }
    record Result(List<Row> items, Long total, String next, String revision, String status, Long lastSuccess,
                  long expires, Map<String,UUID> batches, Long persons, Long follows, Long stores, List<Ref> employees,
                  Map<String,Integer> summary, List<String> teams, List<String> tags, List<DepartmentNode> departments) {
        public Result(List<Row> items, Long total, String next, String revision, String status, Long lastSuccess,
                      long expires, Map<String,UUID> batches, Long persons, Long follows, Long stores, List<Ref> employees){
            this(items,total,next,revision,status,lastSuccess,expires,batches,persons,follows,stores,employees,null,List.of(),List.of(),List.of());
        }
        public Result(List<Row> items, Long total, String next, String revision, String status, Long lastSuccess,
                      long expires, Map<String,UUID> batches, Long persons, Long follows, Long stores, List<Ref> employees,
                      Map<String,Integer> summary){
            this(items,total,next,revision,status,lastSuccess,expires,batches,persons,follows,stores,employees,summary,List.of(),List.of(),List.of());
        }
        public Result(List<Row> items, Long total, String next, String revision, String status, Long lastSuccess,
                      long expires, Map<String,UUID> batches, Long persons, Long follows, Long stores, List<Ref> employees,
                      Map<String,Integer> summary, List<String> teams, List<String> tags){
            this(items,total,next,revision,status,lastSuccess,expires,batches,persons,follows,stores,employees,summary,teams,tags,List.of());
        }
    }
    default boolean directory(){return false;}
    Result read(Access access, Query query, String identity, String after, long now);
    void recheck(String tenant, Map<String,UUID> batches);
}
