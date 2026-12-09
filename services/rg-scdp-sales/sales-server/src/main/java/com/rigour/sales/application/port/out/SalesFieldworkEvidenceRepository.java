package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.model.SalesFieldworkEvidenceModels.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SalesFieldworkEvidenceRepository {
    List<DeviceEvent> devices(UUID tenant, UUID profile, UUID day);
    record PunchRecord(UUID profile, UUID id, String code, String action, String number, java.time.Instant occurred,
            java.time.Instant received, boolean photo, java.math.BigDecimal longitude, java.math.BigDecimal latitude, UUID related) {}
    Optional<String> currentUsual(UUID tenant, UUID profile);
    Optional<PunchRecord> punch(UUID tenant, UUID id);
    Optional<Capture> capture(UUID tenant, UUID visit);
    VisitHistory history(UUID tenant, Capture current, SalesManagementDirectory.Access scope,
            int page, int size, boolean throughVisit);
}
