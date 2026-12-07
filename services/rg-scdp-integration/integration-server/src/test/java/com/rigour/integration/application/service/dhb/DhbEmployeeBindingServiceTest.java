package com.rigour.integration.application.service.dhb;

import com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch;
import com.rigour.integration.api.v1.model.DhbApiModels.ConnectorView;
import com.rigour.integration.application.port.out.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class DhbEmployeeBindingServiceTest {
    private final DhbIntegrationStore store=mock(DhbIntegrationStore.class);
    private final DhbClient client=mock(DhbClient.class);
    private final HrDhbStaffSyncClient hr=mock(HrDhbStaffSyncClient.class);
    private final UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID();
    private final DhbEmployeeBindingService service=new DhbEmployeeBindingService(store,client,hr);
    private DhbClient.Staff staff(String id) {
        return new DhbClient.Staff(id,id,"account-id","S","wp","王朋",null,"合肥市",null,null,null,null,
                "13800000001",null,null,null,null,null,Map.of("staff_id",id));
    }
    private void config() {
        when(store.connector(tenant,connector)).thenReturn(new ConnectorView(connector,tenant,"DHB","DHB","https://source.invalid","env://DHB","ACTIVE",1));
    }
    @Test void completeDirectoryIsForwardedToHrWithTenantAndRawEvidence() {
        config();
        when(client.getStaff(any(),any())).thenReturn(new DhbClient.Page<>(new DhbClient.PageRequest(0,100),1,List.of(staff("12"))));
        when(hr.reconcileBindings(any(),any())).thenReturn(List.of(new DhbEmployeeBindingBatch.Outcome("12","E1","LINKED","matched")));
        var step=service.reconcile(DhbSyncOrchestrationService.serviceCaller(tenant),connector);
        assertThat(step.changed()).isEqualTo(1);
        verify(hr).reconcileBindings(argThat(c -> tenant.equals(c.tenantId()) && c.roles().contains("DHB_SYNC_ORCHESTRATOR")),
                argThat(b -> connector.equals(b.connectorId()) && b.staff().size()==1 && "12".equals(b.staff().getFirst().sourceId())));
        verify(store).persistRawLandings(eq(tenant),eq(connector),any());
    }
    @Test void truncatedOrRepeatedDirectoryNeverCreatesBindings() {
        config();
        when(client.getStaff(any(),any())).thenReturn(new DhbClient.Page<>(new DhbClient.PageRequest(0,100),2,List.of(staff("12"))));
        assertThatThrownBy(() -> service.reconcile(DhbSyncOrchestrationService.serviceCaller(tenant),connector))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("不完整");
        when(client.getStaff(any(),any())).thenReturn(new DhbClient.Page<>(new DhbClient.PageRequest(0,100),2,List.of(staff("12"),staff("12"))));
        assertThatThrownBy(() -> service.reconcile(DhbSyncOrchestrationService.serviceCaller(tenant),connector))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("分页重复");
        verifyNoInteractions(hr);
    }
}
