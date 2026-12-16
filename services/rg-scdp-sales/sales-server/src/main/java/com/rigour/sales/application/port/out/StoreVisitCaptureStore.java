package com.rigour.sales.application.port.out;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.*;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationEvidence;
import java.util.UUID;
public interface StoreVisitCaptureStore {
    record Link(String storeId,String visitId,String ownershipId,java.time.Instant offlineEndedAt){}
    Link link(UUID tenant,UUID capture);
    boolean cancel(UUID tenant,UUID capture,String reason,java.time.Instant now);
    com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted fieldwork(UUID tenant,UUID capture,boolean lock);
    void fieldwork(UUID tenant,UUID capture,com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted accepted);
    default void create(UUID tenant,UUID profile,UUID workDay,UUID capture,Context context,LocationEvidence location,UUID visitPlanId) {
        create(tenant,profile,workDay,capture,context,location,visitPlanId,null);
    }
    default void create(UUID tenant,UUID profile,UUID workDay,UUID capture,Context context,LocationEvidence location,
                        UUID visitPlanId,java.time.Instant offlineEnd) {
        create(tenant,profile,workDay,capture,context,location,visitPlanId,offlineEnd,null);
    }
    void create(UUID tenant,UUID profile,UUID workDay,UUID capture,Context context,LocationEvidence location,
                UUID visitPlanId,java.time.Instant offlineEnd,java.time.Instant sampledAt);
}
