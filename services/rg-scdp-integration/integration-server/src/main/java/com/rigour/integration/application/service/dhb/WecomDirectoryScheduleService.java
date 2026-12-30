package com.rigour.integration.application.service.dhb;

import com.rigour.integration.application.port.out.SyncScheduleStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.scheduling.*;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Set;

/** 企微客户目录同步计划服务（统一托管于 integration_sync_schedule，由采集器按计划执行）。 */
@Service
public class WecomDirectoryScheduleService {
    public static final String KEY = "WECOM_DIRECTORY";
    private static final ScheduleSettings DEFAULT_SETTINGS =
            new ScheduleSettings(true, "FIXED_DELAY", 5, null);

    private final SyncScheduleStore store;
    private final Clock clock;

    public WecomDirectoryScheduleService(SyncScheduleStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public ScheduleView get() {
        var actor = authorize(false);
        return store.find(actor.tenantId().toString(), KEY)
                .orElseGet(
                        () ->
                                new ScheduleView(
                                        KEY,
                                        DEFAULT_SETTINGS,
                                        0,
                                        false,
                                        null,
                                        null,
                                        null,
                                        null,
                                        "尚未由同步中心保存计划；保存后按此处规则自动同步企微客户。",
                                        null));
    }

    public ScheduleView save(SaveScheduleCommand command) {
        var actor = authorize(true);
        return store.save(
                actor.tenantId().toString(),
                KEY,
                command,
                actor.principalId().toString(),
                clock.instant());
    }

    public ScheduleView triggerNow() {
        var actor = authorize(true);
        return store.triggerNow(
                actor.tenantId().toString(),
                KEY,
                DEFAULT_SETTINGS,
                actor.principalId().toString(),
                clock.instant());
    }

    private static CallerIdentity authorize(boolean write) {
        var actor = AuthorizationContext.requireCurrent();
        if (actor == null || actor.tenantId() == null || actor.userId() == null) {
            throw new AuthorizationDeniedException("tenant-user-caller");
        }
        var required =
                write
                        ? Set.of("integration:dhb:read", "integration:dhb:write")
                        : Set.of("integration:dhb:read");
        if (!actor.permissions().contains("*:*:*") && !actor.permissions().containsAll(required)) {
            throw new AuthorizationDeniedException(
                    write ? "integration:dhb:write" : "integration:dhb:read");
        }
        return actor;
    }
}
