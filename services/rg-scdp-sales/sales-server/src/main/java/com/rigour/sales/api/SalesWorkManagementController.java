package com.rigour.sales.api;

import com.rigour.sales.api.v1.SalesWorkManagementApi;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.ManagementDashboardView;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.ManagementRecordingSessionView;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.ManagementVisitEvidenceView;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.ReviewVisitCommand;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.ReviewVisitResultView;
import com.rigour.sales.api.v1.model.SalesWorkManagementApiModels.VisitReviewQueueView;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayTrackView;
import com.rigour.sales.application.service.SalesWorkAttendanceService;
import com.rigour.sales.application.service.SalesWorkManagementService;
import com.rigour.shared.core.api.ApiResponse;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** 供应链 SCDP Web 销售管控台查询入口。 */
@RestController
public final class SalesWorkManagementController {

    private final SalesWorkManagementService service;
    private final SalesWorkAttendanceService attendanceService;

    public SalesWorkManagementController(SalesWorkManagementService service,
                                         SalesWorkAttendanceService attendanceService) {
        this.service = service;
        this.attendanceService = attendanceService;
    }

    @GetMapping(SalesWorkManagementApi.DASHBOARD_PATH)
    public ApiResponse<ManagementDashboardView> dashboard(
            @RequestParam("from") LocalDate from,
            @RequestParam("to") LocalDate to) {
        return ApiResponse.success(service.dashboard(from, to));
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_QUEUE_PATH)
    public ApiResponse<VisitReviewQueueView> reviewQueue(
            @RequestParam("from") LocalDate from,
            @RequestParam("to") LocalDate to,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        return ApiResponse.success(service.reviewQueue(from, to, page, pageSize));
    }

    @PutMapping(SalesWorkManagementApi.REVIEW_VISIT_PATH)
    public ApiResponse<ReviewVisitResultView> reviewVisit(
            @PathVariable("visitId") UUID visitId,
            @RequestBody ReviewVisitCommand command) {
        return ApiResponse.success(service.reviewVisit(visitId, command));
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_RECORDINGS_PATH)
    public ApiResponse<ManagementRecordingSessionView> reviewRecordings(
            @PathVariable("visitId") UUID visitId) {
        return ApiResponse.success(service.reviewRecordings(visitId));
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_RECORDING_CLIP_PATH)
    public ResponseEntity<byte[]> reviewRecordingClip(
            @PathVariable("visitId") UUID visitId,
            @PathVariable("clipId") UUID clipId) {
        var content = service.reviewRecordingClip(visitId, clipId);
        byte[] bytes = content.bytes();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(content.mediaType()))
                .contentLength(bytes.length)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"recording-" + clipId + "\"")
                .body(bytes);
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_RECORDINGS_PATH + "/playback")
    public ApiResponse<com.rigour.sales.api.v1.model.VisitRecordingPlayback> playback(@PathVariable("visitId") UUID visitId) {
        return ApiResponse.success(service.preparePlayback(visitId));
    }
    @GetMapping(SalesWorkManagementApi.REVIEW_RECORDINGS_PATH + "/playback/{version}/reviewed")
    public ApiResponse<Boolean> playbackReviewed(@PathVariable("visitId") UUID visit, @PathVariable("version") String version,
            @RequestParam("since") java.time.Instant since) {
        return ApiResponse.success(service.playedForReview(visit, version, since));
    }
    @GetMapping(SalesWorkManagementApi.REVIEW_RECORDINGS_PATH + "/playback/{version}")
    public ResponseEntity<byte[]> playbackContent(@PathVariable("visitId") UUID visitId,@PathVariable("version") String version) {
        var content=service.reviewRecording(visitId,version);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.mediaType()))
                .contentLength(content.bytes().length).header(HttpHeaders.CACHE_CONTROL,"no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION,"inline; filename=\"recording.m4a\"").body(content.bytes());
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_EVIDENCE_PATH)
    public ApiResponse<ManagementVisitEvidenceView> reviewEvidence(
            @PathVariable("visitId") UUID visitId) {
        return ApiResponse.success(service.reviewEvidence(visitId));
    }

    @GetMapping(SalesWorkManagementApi.PUNCH_PHOTO_PATH)
    public ResponseEntity<byte[]> punchPhoto(@PathVariable("profile") UUID profile, @PathVariable("punchId") UUID punchId) {
        var content = attendanceService.punchPhoto(profile, punchId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.mediaType()))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store").body(content.bytes());
    }

    @GetMapping(SalesWorkManagementApi.REVIEW_EVIDENCE_PHOTO_PATH)
    public ResponseEntity<byte[]> reviewEvidencePhoto(
            @PathVariable("visitId") UUID visitId,
            @PathVariable("evidenceId") UUID evidenceId) {
        var content = service.reviewEvidencePhoto(visitId, evidenceId);
        byte[] bytes = content.bytes();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(content.mediaType()))
                .contentLength(bytes.length)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"storefront-" + evidenceId + "\"")
                .body(bytes);
    }

    @GetMapping(SalesWorkManagementApi.MANAGEMENT_TRACK_PATH)
    public ApiResponse<WorkDayTrackView> managementTrack(
            @PathVariable("salesProfileId") UUID salesProfileId,
            @RequestParam("date") LocalDate date) {
        return ApiResponse.success(attendanceService.managementTrack(salesProfileId, date));
    }
}
