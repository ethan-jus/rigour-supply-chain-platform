package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.StoreMatch.*;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.domain.store.StoreMatcher;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import java.util.*;

public interface StoreMatchStore {
    record Index(String version,StoreMatcher matcher,Map<Long,String> phoneVersions){
        public Index{phoneVersions=Map.copyOf(phoneVersions);}
    }
    boolean completed(Batch batch,String digest);
    Index index(Batch batch,AdminDivisionCatalog catalog);
    int advance(Batch batch,String digest,Index index,AdminDivisionCatalog catalog);
    Page read(StoreScope match,StoreScope library,String city,String state,int page,int size);
    void audit(UUID tenant,UUID actor,String action,UUID run,String outcome);
}
