package com.rigour.sales.application.port.out;

import com.rigour.merchant.api.v1.model.MatchCorrection.Effect;

public interface MatchEffectInbox {
    void apply(Effect effect);
}
