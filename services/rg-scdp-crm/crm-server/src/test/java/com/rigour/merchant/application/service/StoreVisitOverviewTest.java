package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.rigour.merchant.api.StoreVisitQueryController;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Summary;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.merchant.application.port.out.StoreVisitQueryStore;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class StoreVisitOverviewTest {
    private final StorePoolService pools = mock(StorePoolService.class);
    private final StoreReferenceClient references = mock(StoreReferenceClient.class);
    private final StoreVisitQueryStore store = mock(StoreVisitQueryStore.class);
    private final StoreVisitQueryService service = new StoreVisitQueryService(pools, store, references,
            java.time.Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"),java.time.ZoneOffset.UTC));
    private final String action = "crm:store:history-read";
    private final LocalDate day = LocalDate.of(2026, 12, 31);

    private StoreAccessView access(String employee) {
        return new StoreAccessView("tenant", "user", action, 1, employee, null, null, null,
                Set.of(action), List.of(), false, List.of());
    }

    @Test void usesAuthenticatedEmployeeAndShanghaiDatesWithoutFetchingSnapshotsOrAnAreaDirectory() throws Exception {
        when(references.access(action)).thenReturn(access("42"));
        when(store.summary("tenant", "42", Instant.parse("2026-12-30T16:00:00Z"),
                Instant.parse("2027-01-01T16:00:00Z"))).thenReturn(new Summary(4, 1, 2));
        var mvc = MockMvcBuilders.standaloneSetup(new StoreVisitQueryController(service)).build();
        mvc.perform(get("/api/v1/crm/store-visits/me").param("summaryOnly", "true")
                        .param("from", "2026-12-31").param("to", "2027-01-01").param("employeeId", "99"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.summary.totalVisitCount").value(4))
                .andExpect(jsonPath("$.data.summary.effectiveVisitCount").value(1))
                .andExpect(jsonPath("$.data.summary.firstVisitCount").value(2))
                .andExpect(jsonPath("$.data.items").doesNotExist()).andExpect(jsonPath("$.data.active").doesNotExist());
        verify(references).access(action);
        verifyNoMoreInteractions(references);
        verifyNoInteractions(pools);
    }

    @Test void bothDirectPersonalRoutesRejectDatesOutsideBusinessHistoryBeforeResolvingScope() {
        for (var date : List.of(LocalDate.of(2025,12,31),LocalDate.of(2027,1,2))) {
            assertThatThrownBy(() -> service.overview(date,date))
                    .isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
            assertThatThrownBy(() -> service.list(date,date,"all","ALL",null,1,20))
                    .isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        }
        verifyNoInteractions(references,pools,store);
    }

    @Test void permitsThePersonalInterruptedCaptureFilterWithinTheBusinessWindow() {
        var scope = mock(StoreScope.class, RETURNS_DEEP_STUBS);
        when(scope.access().employeeId()).thenReturn("42");
        when(pools.scope(action)).thenReturn(scope);
        service.list(day,day,"all","PENDING_REVIEW",null,1,20);
        verify(store).list(scope,Instant.parse("2026-12-30T16:00:00Z"),Instant.parse("2026-12-31T16:00:00Z"),
                "all","PENDING_REVIEW",null,1,20);
        assertThatThrownBy(() -> service.list(day,day,"all","UNKNOWN",null,1,20))
                .isInstanceOf(RequestValidationException.class);
        verifyNoMoreInteractions(store);
    }

    @Test void invalidPeriodMissingEmployeeAndDeniedHistoryNeverReturnZeroes() {
        assertThatThrownBy(() -> service.overview(day, day.minusDays(1))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(() -> service.overview(day, day.plusDays(367))).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(references);
        when(references.access(action)).thenReturn(access(null)).thenThrow(new AuthorizationDeniedException(action));
        assertThatThrownBy(() -> service.overview(day, day)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(() -> service.overview(day, day)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
}
