package com.rigour.tenant.iam.api.controller.internal;

import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.*;
import com.rigour.tenant.iam.application.port.out.WorkbenchLoginReader;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalWorkbenchDeviceControllerTest {
    private static final UUID SALES = UUID.nameUUIDFromBytes("service:rigour-sales-work-service".getBytes(StandardCharsets.UTF_8));
    private static final String READ = "iam:workbench:device-history";
    private final UUID tenant = UUID.randomUUID();
    private final LoginQuery query = new LoginQuery("employee", LocalDate.of(2026,12,28));
    private final WorkbenchLoginReader reader = mock(WorkbenchLoginReader.class);
    private final InternalWorkbenchDeviceController controller = new InternalWorkbenchDeviceController(reader);

    private CallerIdentity caller(UUID id, UUID tenantId, Set<String> permissions) {
        return new CallerIdentity("SERVICE", id, tenantId, null, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), permissions);
    }

    @Test void requiresSalesCallerTenantAndPermission() {
        try (var auth = mockStatic(AuthorizationContext.class, CALLS_REAL_METHODS)) {
            for (var actor : List.of(caller(SALES, tenant, Set.of()), caller(SALES, null, Set.of(READ)),
                    caller(UUID.randomUUID(), tenant, Set.of(READ)))) {
                auth.when(AuthorizationContext::current).thenReturn(Optional.of(actor));
                assertThatThrownBy(() -> controller.logins(query)).isInstanceOf(AuthorizationDeniedException.class);
            }
            verifyNoInteractions(reader);
        }
    }

    @Test void validatesQueryAndReturnsOnlyRequestedTenantEmployeeAndDay() {
        try (var auth = mockStatic(AuthorizationContext.class, CALLS_REAL_METHODS)) {
            auth.when(AuthorizationContext::current).thenReturn(Optional.of(caller(SALES, tenant, Set.of(READ))));
            assertThatThrownBy(() -> controller.logins(new LoginQuery(" ", query.date())))
                    .isInstanceOf(RequestValidationException.class);
            verifyNoInteractions(reader);
            when(reader.read(tenant, query.employeeCode(), query.date()))
                    .thenReturn(List.of(new WorkbenchLoginReader.Login(Instant.EPOCH, "D-1")));
            assertThat(controller.logins(query).data()).containsExactly(new LoginEvent(Instant.EPOCH, "D-1"));
        }
    }
}
