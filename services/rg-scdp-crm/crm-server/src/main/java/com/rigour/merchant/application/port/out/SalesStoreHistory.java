package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.StoreHistoryFact;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft;
import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import java.util.List;

public interface SalesStoreHistory {
    List<StoreHistoryFact> history(String tenant,String store);
    Draft draft(String tenant,String store,String visit);
    List<Entry> files(String tenant,String store);
    MediaSource media(String tenant,String store,String visit,String attachment);
}
