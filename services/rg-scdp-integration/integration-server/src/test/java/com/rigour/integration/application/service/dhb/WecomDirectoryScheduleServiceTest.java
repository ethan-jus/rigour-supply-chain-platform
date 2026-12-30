package com.rigour.integration.application.service.dhb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.rigour.integration.application.port.out.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.scheduling.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class WecomDirectoryScheduleServiceTest {
    @Test
    void enforcesPermissionsAndSupportsSaveTriggerAndDhbIsolation() {
        var store = mock(SyncScheduleStore.class);
        Instant now = Instant.parse("2026-12-29T09:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        var service = new WecomDirectoryScheduleService(store, clock);

        UUID tenant = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        var reader = new CallerIdentity("TENANT", user, tenant, user, null, user, 0, 0, 0,
                Set.of(), Set.of("integration:dhb:read"));
        var writer = new CallerIdentity("TENANT", user, tenant, user, null, user, 0, 0, 0,
                Set.of(), Set.of("integration:dhb:read", "integration:dhb:write"));

        when(store.find(tenant.toString(), WecomDirectoryScheduleService.KEY)).thenReturn(Optional.empty());
        var savedView = new ScheduleView(
                WecomDirectoryScheduleService.KEY,
                new ScheduleSettings(true, "FIXED_DELAY", 5, null),
                1, true, now.plusSeconds(300), null, null, null, null, null);
        when(store.save(eq(tenant.toString()), eq(WecomDirectoryScheduleService.KEY), any(), eq(user.toString()), eq(now)))
                .thenReturn(savedView);
        when(store.triggerNow(eq(tenant.toString()), eq(WecomDirectoryScheduleService.KEY), any(), eq(user.toString()), eq(now)))
                .thenReturn(savedView);

        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(reader);
            var def = service.get();
            assertThat(def.key()).isEqualTo("WECOM_DIRECTORY");
            assertThat(def.managed()).isFalse();
            assertThat(def.settings().intervalMinutes()).isEqualTo(5);
            assertThatThrownBy(() -> service.save(new SaveScheduleCommand(new ScheduleSettings(true, "FIXED_DELAY", 5, null), 0)))
                    .isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(service::triggerNow)
                    .isInstanceOf(AuthorizationDeniedException.class);

            auth.when(AuthorizationContext::requireCurrent).thenReturn(writer);
            assertThat(service.save(new SaveScheduleCommand(new ScheduleSettings(true, "FIXED_DELAY", 5, null), 0)).version())
                    .isEqualTo(1);
            assertThat(service.triggerNow().key()).isEqualTo("WECOM_DIRECTORY");
        }

        // 确保订货宝调度器 tick() 完全忽略 WECOM_DIRECTORY，不会尝试按 UUID 解析它
        var jobs = mock(DhbPageSyncJobStore.class);
        var worker = mock(DhbPageSyncJobService.class);
        var orch = mock(DhbSyncOrchestrationService.class);
        when(worker.isStopping()).thenReturn(false);
        when(store.running()).thenReturn(List.of(new SyncScheduleStore.Entry(tenant.toString(), savedView, now)));
        when(store.due(now)).thenReturn(List.of(new SyncScheduleStore.Entry(tenant.toString(), savedView, now)));
        var dhbService = new DhbScheduleService(store, jobs, worker, orch, clock);
        dhbService.tick();
        verify(jobs, never()).find(any(), any());
        verify(worker, never()).startScheduled(any(), any(), any());
    }
}
