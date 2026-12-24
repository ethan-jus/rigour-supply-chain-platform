package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.PersonLink.*;
import java.util.List;

public interface MatchEffects {
    interface Gateway { Receipt refresh(Envelope request); }
    List<Delivery> claim(String tenant);
    void local(Effect e);
    void complete(Delivery d,String receipt);
    void fail(Delivery d);
}
