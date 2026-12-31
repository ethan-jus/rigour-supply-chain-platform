package com.rigour.sales.application.service;

import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Page;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Overview;
import com.rigour.sales.application.port.out.CrmStoreVisitClient;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.core.time.WorkbenchHistory;
import java.time.Clock;
import java.time.LocalDate;
import org.springframework.stereotype.Service;

/** App 拜访工作台读取入口；正式拜访事实及有效性始终由 CRM 提供，不重复持久化。 */
@Service
public class SalesVisitWorkbenchService {
    private final CrmStoreVisitClient crm;
    private final Clock clock;
    public SalesVisitWorkbenchService(CrmStoreVisitClient crm, Clock clock) {
        this.crm = crm;
        this.clock = clock;
    }
    private void validate(LocalDate from, LocalDate to) {
        AuthorizationContext.requirePermission("sales:visit:own:read");
        WorkbenchHistory.at(clock).requireRange(from, to);
    }
    public Overview overview(LocalDate from, LocalDate to) {
        validate(from, to);
        return crm.ownVisitOverview(from, to);
    }
    public Page visits(LocalDate from,LocalDate to,String kind,String status,String keyword,int page,int size) {
        validate(from, to);
        return crm.ownVisits(from,to,kind,status,keyword,page,size);
    }
}
