package com.rigour.integration.application.service.dhb;

import com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch;
import com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView;
import com.rigour.integration.application.port.out.*;
import com.rigour.shared.context.CallerIdentity;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 客户同步前核对来源账号；完整目录完成后才允许新增身份关联。 */
public final class DhbEmployeeBindingService {
    private final DhbIntegrationStore store;
    private final DhbClient client;
    private final HrDhbStaffSyncClient hr;
    private final JsonMapper json = JsonMapper.builder().build();
    public DhbEmployeeBindingService(DhbIntegrationStore store, DhbClient client, HrDhbStaffSyncClient hr) {
        this.store = store; this.client = client; this.hr = hr;
    }

    public DhbSyncOrchestrationStepView reconcile(CallerIdentity caller, UUID connectorId) {
        var config = store.connector(caller.tenantId(), connectorId);
        var connector = new DhbClient.Connector(caller.tenantId(), connectorId, config.baseUrl(), config.authSecretRef());
        var identities = new LinkedHashMap<String, DhbEmployeeBindingBatch.Identity>();
        for (int begin = 0; begin < 5000; begin += 100) {
            var page = client.getStaff(connector, new DhbClient.StaffQuery(
                    new DhbClient.PageRequest(begin, 100), null, null, null, null, null));
            for (var s : page.items()) {
                String id = text(s.staffId());
                var identity = new DhbEmployeeBindingBatch.Identity(id, text(s.accountName()), text(s.staffName()),
                        text(s.mobile()), text(s.branchName()), json.writeValueAsString(s.attributes()));
                if (identities.putIfAbsent(id, identity) != null)
                    throw new IllegalStateException("员工目录分页重复，未执行自动关联");
            }
            store.persistRawLandings(caller.tenantId(), connectorId, page.items().stream().map(s ->
                    new DhbIntegrationStore.RawLanding("STAFF", s.staffId(), s.updatedAt(), s.attributes())).toList());
            if (page.items().size() < 100 || begin + page.items().size() >= page.total()) {
                if (identities.size() != page.total())
                    throw new IllegalStateException("员工目录数量不完整，未执行自动关联");
                var outcomes = hr.reconcileBindings(caller, new DhbEmployeeBindingBatch(connectorId, List.copyOf(identities.values())));
                long linked = outcomes.stream().filter(o -> "LINKED".equals(o.status())).count();
                var unmatched = outcomes.stream().filter(o -> "UNMATCHED".equals(o.status())).map(DhbEmployeeBindingBatch.Outcome::sourceId).toList();
                return new DhbSyncOrchestrationStepView("HR", "EMPLOYEE_BINDING", unmatched.isEmpty() ? "SUCCEEDED" : "SUCCEEDED_WITH_WARNINGS",
                        null, identities.size(), linked, unmatched.size(), Map.of(),
                        "新增账号关联 " + linked + "；待核来源员工 " + unmatched + "；保留HR主档和已有人工关联");
            }
        }
        throw new IllegalStateException("员工目录超过核对上限，未执行自动关联");
    }
    private static String text(String value) { return value == null ? "" : value.strip(); }
}
