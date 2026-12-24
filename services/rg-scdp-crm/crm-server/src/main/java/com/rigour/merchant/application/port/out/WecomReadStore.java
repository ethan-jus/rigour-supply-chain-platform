package com.rigour.merchant.application.port.out;

import com.rigour.integration.api.v1.model.WecomRead.Batch;
import com.rigour.merchant.api.v1.model.WecomStatus.*;
import com.rigour.merchant.api.v1.model.WecomScene;
import com.rigour.merchant.application.service.StoreScope;
import java.util.Map;

public interface WecomReadStore {
    void renew(Batch batch);
    Result read(StoreScope base,Map<String,StoreScope> rights,Query q,boolean detail);
    WecomScene.Page candidates(StoreScope base,StoreScope identity,WecomScene.Lookup lookup);
}
