package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Page;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Overview;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.merchant.application.port.out.StoreVisitQueryStore;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class StoreVisitQueryService {
    private static final String HISTORY = "crm:store:history-read";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final StorePoolService pools;
    private final StoreVisitQueryStore store;
    private final StoreReferenceClient references;
    public StoreVisitQueryService(StorePoolService pools, StoreVisitQueryStore store, StoreReferenceClient references) {
        this.pools = pools;
        this.store = store;
        this.references = references;
    }

    private static void validateDates(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to) || ChronoUnit.DAYS.between(from,to) > 366)
            throw new RequestValidationException("拜访查询条件无效");
    }
    private static Instant start(LocalDate day) { return day.atStartOfDay(BUSINESS_ZONE).toInstant(); }

    public Overview overview(LocalDate from, LocalDate to) {
        validateDates(from, to);
        // 本人统计直接采用 IAM 授权身份，不需要为明细地址构建行政区划和部门成员表。
        var access = references.access(HISTORY);
        if (access.employeeId() == null) throw new RequestValidationException("当前账号未关联员工");
        return new Overview(store.summary(access.tenantId(), access.employeeId(), start(from), start(to.plusDays(1))));
    }

    public Page list(LocalDate from,LocalDate to,String kind,String status,String keyword,int page,int size) {
        validateDates(from, to);
        if(page<1||page>100000||size<1||size>100
            ||keyword!=null&&keyword.length()>100||!Set.of("all","effective","first").contains(kind)
            ||!Set.of("ALL","IN_PROGRESS","PENDING_SUBMIT","SUBMITTED","PROCESSING","INSUFFICIENT","ERROR","APPEALED","EFFECTIVE","VISITED","COMMUNICATED","INVALID","VOID","CANCELLED").contains(status))
            throw new RequestValidationException("拜访查询条件无效");
        var scope=pools.scope(HISTORY);
        if(scope.access().employeeId()==null)throw new RequestValidationException("当前账号未关联员工");
        return store.list(scope,start(from),start(to.plusDays(1)),
            kind,status,keyword,page,size);
    }
}
