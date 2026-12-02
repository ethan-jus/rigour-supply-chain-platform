package com.rigour.analytics.application.port.out;

import com.rigour.analytics.api.v1.model.CollectionOrder;
import com.rigour.analytics.application.service.BiDataScopeService.ScopedSelection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public interface CollectionResultsStore {
    List<CollectionOrder> report(ScopedSelection scope, LocalDate day, LocalDate through,
                                 LocalDate orderFrom, LocalDate orderTo, LocalDate receiptFrom, Instant now);
}
