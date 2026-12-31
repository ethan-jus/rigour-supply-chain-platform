package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.api.v1.model.WecomModels.Store;
import com.rigour.merchant.application.service.StoreScope;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public interface WecomStoreLinkStore {
    record Rights(StoreScope writer,List<StoreScope> scopes){
        public String tenant(){return writer.access().tenantId();}
        public String actor(){return writer.access().userId();}
        public String employee(){return writer.access().employeeId();}
    }
    boolean fresh(StoreScope subject,Instant now);
    Map<String,List<Store>> confirmed(StoreScope library,List<String> identities);
    Set<String> pending(StoreScope library,List<String> identities);
    Preview preview(Rights actor,Target target,Instant now);
    Receipt submit(Rights actor,Submit command,Instant now);
    Requests requests(Rights actor,boolean review,String cursor,int size,String identityId);
    Preview review(Rights reviewer,String id,Instant now);
    Receipt decide(Rights reviewer,String id,Decision command,Instant now);
    Receipt cancel(Rights actor,String id,Instant now);
}
