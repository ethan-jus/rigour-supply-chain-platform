package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView;
import java.util.Optional;
import java.util.UUID;

public interface PunchAddressHistory {
    Optional<String> previous(UUID tenant, UUID profile, TrackPunchView punch);
    void remember(UUID tenant, UUID profile, TrackPunchView punch, String address);
}
