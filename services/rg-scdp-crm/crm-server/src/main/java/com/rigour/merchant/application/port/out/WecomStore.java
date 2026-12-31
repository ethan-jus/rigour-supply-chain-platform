package com.rigour.merchant.application.port.out;
import com.rigour.merchant.api.v1.model.WecomModels.*;
import com.rigour.merchant.application.service.StoreScope;
import java.time.Instant;
import java.time.LocalDate;
import com.rigour.shared.core.time.WorkbenchHistory;
public interface WecomStore {
    record Period(LocalDate from,LocalDate to){
        public Instant start(){return from.atStartOfDay(WorkbenchHistory.ZONE).toInstant();}
        public Instant until(){return to.plusDays(1).atStartOfDay(WorkbenchHistory.ZONE).toInstant();}
    }
    record Search(String filter,String keyword,Period period) {}
    StoreSummary storeSummary(StoreScope scope,String store);
    default Summary summary(StoreScope scope,boolean mine,Instant from,Instant now){
        return summary(scope,mine,from,now,null);
    }
    Summary summary(StoreScope scope,boolean mine,Instant from,Instant now,Period period);
    default Page list(StoreScope scope,boolean mine,boolean pending,String cursor,int size){
        return list(scope,mine,new Search(pending?"PENDING":"ALL","",null),cursor,size);
    }
    Page list(StoreScope scope,boolean mine,Search search,String cursor,int size);
    Page project(StoreScope scope,Search search,com.rigour.merchant.api.v1.model.WecomCustomer.Page directory);
    void accept(Snapshot snapshot,Instant now);
}
