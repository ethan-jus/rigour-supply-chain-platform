package com.rigour.sales.api;

import com.rigour.sales.api.v1.SalesWorkApi;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceMonthView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckInCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckOutCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.InterruptionCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationBatchCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationBatchResult;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayTrackView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayView;
import com.rigour.sales.application.service.SalesWorkAttendanceService;
import com.rigour.shared.core.api.ApiResponse;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.ResumeWorkCommand;
import com.rigour.shared.core.exception.RequestValidationException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 阶段 2 外勤事实写入和本人工作日查询 API。 */
@RestController
public final class SalesWorkAttendanceController {

    private final SalesWorkAttendanceService service;

    private final ObjectMapper json;

    public SalesWorkAttendanceController(SalesWorkAttendanceService service, ObjectMapper json) {
        this.json = json;
        this.service = service;
    }

    @GetMapping("/api/v1/sales/me/attendance-context")
    public ApiResponse<com.rigour.sales.api.v1.model.SalesWorkApiModels.AttendanceContextView> attendanceContext() {
        return ApiResponse.success(service.attendanceContext());
    }

    @PostMapping(path = SalesWorkApi.CHECK_IN_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<WorkDayView> checkInWithPhoto(
            @RequestParam("command") String command, @RequestPart("file") MultipartFile file) {
        return ApiResponse.success(service.checkIn(decode(command, CheckInCommand.class), file));
    }

    @PostMapping(SalesWorkApi.CHECK_IN_PATH)
    public ApiResponse<WorkDayView> checkIn(@RequestBody CheckInCommand command) {
        return ApiResponse.success(service.checkIn(command));
    }

    @PostMapping(SalesWorkApi.LOCATION_BATCH_PATH)
    public ApiResponse<LocationBatchResult> uploadLocationPoints(
            @PathVariable("workDayId") UUID workDayId, @RequestBody LocationBatchCommand command) {
        return ApiResponse.success(service.uploadLocationPoints(workDayId, command));
    }

    @PostMapping(path = SalesWorkApi.RESUME_WORK_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<WorkDayView> resumeWorkWithPhoto(
            @PathVariable("workDayId") UUID workDayId,
            @RequestParam("command") String command, @RequestPart("file") MultipartFile file) {
        return ApiResponse.success(service.resumeWork(workDayId, decode(command, ResumeWorkCommand.class), file));
    }

    @PostMapping(SalesWorkApi.RESUME_WORK_PATH)
    public ApiResponse<WorkDayView> resumeWork(@PathVariable("workDayId") UUID workDayId,
            @RequestBody com.rigour.sales.api.v1.model.SalesWorkApiModels.ResumeWorkCommand command) {
        return ApiResponse.success(service.resumeWork(workDayId, command));
    }

    @GetMapping(SalesWorkApi.UNFINISHED_VISITS_PATH)
    public ApiResponse<List<UnfinishedVisitView>> unfinishedVisits(@PathVariable("workDayId") UUID workDayId) {
        return ApiResponse.success(service.unfinishedVisits(workDayId));
    }

    @PostMapping(path = SalesWorkApi.CHECK_OUT_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<WorkDayView> checkOutWithPhoto(
            @PathVariable("workDayId") UUID workDayId,
            @RequestParam("command") String command, @RequestPart("file") MultipartFile file) {
        return ApiResponse.success(service.checkOut(workDayId, decode(command, CheckOutCommand.class), file));
    }

    @PostMapping(SalesWorkApi.CHECK_OUT_PATH)
    public ApiResponse<WorkDayView> checkOut(
            @PathVariable("workDayId") UUID workDayId, @RequestBody CheckOutCommand command) {
        return ApiResponse.success(service.checkOut(workDayId, command));
    }

    @PostMapping(SalesWorkApi.INTERRUPTION_PATH)
    public ApiResponse<WorkDayView> reportInterruption(
            @PathVariable("workDayId") UUID workDayId, @RequestBody InterruptionCommand command) {
        return ApiResponse.success(service.reportInterruption(workDayId, command));
    }

    private <T> T decode(String command, Class<T> type) {
        try { return json.readValue(command, type); }
        catch (JacksonException e) { throw new RequestValidationException("打卡信息格式不正确"); }
    }

    @GetMapping(SalesWorkApi.WORK_DAY_PATH)
    public ApiResponse<WorkDayView> workDay(@PathVariable("date") LocalDate date) {
        return ApiResponse.success(service.workDay(date));
    }

    @GetMapping(SalesWorkApi.WORK_DAY_MONTH_PATH)
    public ApiResponse<AttendanceMonthView> attendanceMonth(
            @org.springframework.web.bind.annotation.RequestParam("month") String month) {
        return ApiResponse.success(service.attendanceMonth(month));
    }

    @GetMapping(SalesWorkApi.WORK_DAY_TRACK_PATH)
    public ApiResponse<WorkDayTrackView> workDayTrack(@PathVariable("date") LocalDate date) {
        return ApiResponse.success(service.track(date));
    }
}
