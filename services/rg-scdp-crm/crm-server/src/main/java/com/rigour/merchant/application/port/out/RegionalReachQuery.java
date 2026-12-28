package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.RegionalReach.*;
import java.util.Map;

public interface RegionalReachQuery {
    Counts counts(String tenant, Request request);
}
