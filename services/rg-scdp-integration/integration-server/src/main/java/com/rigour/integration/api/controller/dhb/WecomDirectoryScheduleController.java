package com.rigour.integration.api.controller.dhb;

import com.rigour.integration.api.v1.WecomDirectoryScheduleApi;
import com.rigour.integration.application.service.dhb.WecomDirectoryScheduleService;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.scheduling.*;

import org.springframework.web.bind.annotation.RestController;

@RestController
public class WecomDirectoryScheduleController implements WecomDirectoryScheduleApi {
    private final WecomDirectoryScheduleService service;

    public WecomDirectoryScheduleController(WecomDirectoryScheduleService service) {
        this.service = service;
    }

    @Override
    public ApiResponse<ScheduleView> get() {
        return ApiResponse.success(service.get());
    }

    @Override
    public ApiResponse<ScheduleView> save(SaveScheduleCommand command) {
        return ApiResponse.success(service.save(command));
    }

    @Override
    public ApiResponse<ScheduleView> trigger() {
        return ApiResponse.success(service.triggerNow());
    }
}
