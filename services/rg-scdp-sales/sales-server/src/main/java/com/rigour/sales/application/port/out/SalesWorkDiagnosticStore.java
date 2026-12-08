package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.SalesWorkDiagnosticApi.Event;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface SalesWorkDiagnosticStore {
    void append(UUID tenant, UUID actor, List<Event> events, Instant receivedAt);
    int deleteReceivedBefore(Instant cutoff);
}
