package com.rigour.analytics.application.service;

import com.rigour.analytics.api.v1.model.CollectionOrder;
import com.rigour.analytics.application.model.BiBusinessTime;
import com.rigour.analytics.application.port.out.CollectionResultsStore;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class CollectionResultsService {
    private final CollectionResultsStore store;
    private final BiDataScopeService scopes;
    private final Clock clock;

    public CollectionResultsService(CollectionResultsStore store, BiDataScopeService scopes, Clock analyticsClock) {
        this.store = store;
        this.scopes = scopes;
        clock = analyticsClock;
    }

    public List<CollectionOrder> query(LocalDate day, LocalDate through, LocalDate start, LocalDate end,
                                       String region, String owner, LocalDate receiptFrom) {
        var scope = scopes.resolve(region, owner);
        var now = clock.instant();
        var today = now.atZone(BiBusinessTime.ZONE).toLocalDate();
        if (!day.isBefore(today) || through.isAfter(today) || through.isBefore(day) || start.isAfter(end)
                || (receiptFrom != null && (!receiptFrom.isAfter(day) || receiptFrom.isAfter(through))))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择已结束的认定日及有效的下单和回款录入日期范围", List.of());
        var first = receiptFrom == null ? day.plusDays(1) : receiptFrom;
        return store.report(scope, day, through, start, end, first, now);
    }
}
