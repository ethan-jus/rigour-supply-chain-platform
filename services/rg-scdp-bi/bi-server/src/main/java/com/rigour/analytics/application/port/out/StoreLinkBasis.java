package com.rigour.analytics.application.port.out;

import com.rigour.merchant.api.v1.model.SourceLink.*;

public interface StoreLinkBasis {
    Basis read(String tenant, FactIds ids);
}
