package com.rigour.sales.application.port.out;

import com.rigour.merchant.api.v1.model.WecomScene.*;

public interface VisitSceneClient {
    Answer send(Call call);
    Page lookup(Lookup lookup);
}
