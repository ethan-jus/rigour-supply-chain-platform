package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.Appeal;
import com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.AppealCommand;
import com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.Verification;
import com.rigour.merchant.application.port.out.StoreVisitVerificationStore;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StoreVisitVerificationServiceTest {
    private static final String HISTORY = "crm:store:history-read";
    private static final String WRITE = "crm:store:visit-write";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-31T16:10:00Z"), ZoneOffset.UTC);
    private final StorePoolService pools = mock(StorePoolService.class);
    private final StoreVisitVerificationStore store = mock(StoreVisitVerificationStore.class);
    private final StoreVisitVerificationService service = new StoreVisitVerificationService(pools,store,clock);

    private StoreScope scope(String employee, Set<String> permissions) {
        var s = mock(StoreScope.class);
        when(s.access()).thenReturn(new StoreAccessView("tenant","u"+employee,HISTORY,9,employee,
                null,null,null,permissions,List.of(),false,List.of()));
        return s;
    }

    @Test void readOnlyOwnerSeesVerdictAndAppealHistoryButCannotReapply() {
        var s = scope("2",Set.of(HISTORY));
        when(pools.scope(HISTORY)).thenReturn(s);
        when(store.belongsTo(s,"1","20")).thenReturn(true);
        var past = new Appeal("30","RESOLVED","现场确认","INSUFFICIENT","DWELL_TOO_SHORT",clock.instant(),
                "INVALID","已核实",clock.instant(),false);
        for (var state : List.of("FAILED","INSUFFICIENT","PASSED")) {
            var result = new Verification("20",state,"现场已核实",7,true,List.of(past),false,"COMMUNICATED");
            when(store.read(s,"1","20")).thenReturn(result);
            assertThat(service.read("1","20")).isEqualTo(new Verification("20",state,"现场已核实",7,false,List.of(past),false,"COMMUNICATED"));
        }
        verify(pools,never()).scope(WRITE);
        verify(pools,never()).scopeForStore(anyString(),anyString());
    }

    @Test void currentWritePermissionDoesNotOverrideStateOrAnotherOwnersVisit() {
        var s = scope("2",Set.of(HISTORY,WRITE));
        var other = scope("3",Set.of(HISTORY,WRITE));
        when(pools.scope(HISTORY)).thenReturn(s,other);
        when(pools.scopeForStore(HISTORY,"1")).thenReturn(other);
        when(store.belongsTo(s,"1","20")).thenReturn(true);
        var interruption = new Verification("20","INSUFFICIENT","WORK_DAY_CUTOFF",4,false,List.of(),true,"INTERRUPTED");
        when(store.read(s,"1","20")).thenReturn(interruption);
        assertThat(service.read("1","20")).isSameAs(interruption);
        var visible = new Verification("20","FAILED","DWELL_TOO_SHORT",5,true,List.of(),false,"VISITED");
        when(store.read(other,"1","20")).thenReturn(visible);
        assertThat(service.read("1","20").canAppeal()).isFalse();
        verify(pools).scopeForStore(HISTORY,"1");
    }

    @Test void submissionRechecksPermissionEvenAfterAuthorizedRead() {
        var s = scope("2",Set.of(HISTORY,WRITE));
        when(pools.scope(HISTORY)).thenReturn(s);
        when(store.belongsTo(s,"1","20")).thenReturn(true);
        var allowed = new Verification("20","PASSED","AUTO_EVIDENCE_COMPLETE",4,true,List.of(),false,"EFFECTIVE");
        when(store.read(s,"1","20")).thenReturn(allowed);
        assertThat(service.read("1","20")).isSameAs(allowed);
        when(pools.scope(WRITE)).thenThrow(new AuthorizationDeniedException(WRITE));
        var command = new AppealCommand(4,"test-visit-review-0001","请核对录音风险");
        assertThatThrownBy(()->service.appeal("1","20",command)).isInstanceOf(AuthorizationDeniedException.class);
        verify(store,never()).appeal(any(),any(),any(),any(),any());
    }

    @Test void otherSalespersonsHiddenStoreIsCheckedBeforeAnyVerdictOrAppealIsRead() {
        var s = scope("3",Set.of(HISTORY,WRITE));
        when(pools.scope(HISTORY)).thenReturn(s);
        when(pools.scopeForStore(HISTORY,"1")).thenThrow(new AuthorizationDeniedException(HISTORY));
        assertThatThrownBy(()->service.read("1","20")).isInstanceOf(AuthorizationDeniedException.class);
        verify(store,never()).read(any(),any(),any());
    }
}
