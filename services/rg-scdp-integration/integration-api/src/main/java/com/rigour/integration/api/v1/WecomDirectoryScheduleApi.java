package com.rigour.integration.api.v1;

import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.scheduling.*;

import org.springframework.web.bind.annotation.*;

/** 企微客户目录定时同步计划接口（接入系统同步定时任务中心）。 */
public interface WecomDirectoryScheduleApi {
    @GetMapping("/api/v1/integration/sync-schedules/wecom-directory")
    ApiResponse<ScheduleView> get();

    @PutMapping("/api/v1/integration/sync-schedules/wecom-directory")
    ApiResponse<ScheduleView> save(@RequestBody SaveScheduleCommand command);

    @PostMapping("/api/v1/integration/sync-schedules/wecom-directory/trigger")
    ApiResponse<ScheduleView> trigger();
}
