package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.RegionalReach.SalesSnapshot;
import java.util.UUID;

public interface DirectoryStatistics {
    SalesSnapshot snapshot(UUID tenant);
}
