package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.WecomBroadcast.*;
import com.rigour.merchant.application.service.WecomBroadcastService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 企微批量私发消息接口（受 crm:wecom-customer:broadcast 独立按钮权限保护）。 */
@RestController
@RequestMapping("/api/v1/crm/wecom/customers")
public class WecomBroadcastController {
    private final WecomBroadcastService service;

    public WecomBroadcastController(WecomBroadcastService service) {
        this.service = service;
    }

    @PostMapping("/broadcast/upload-image")
    public ResponseEntity<ApiResponse<UploadImageResult>> uploadImage(@RequestBody UploadImageCommand cmd) {
        return noStore(service.uploadImage(cmd));
    }

    @PostMapping("/broadcast/preview")
    public ResponseEntity<ApiResponse<PreviewResult>> preview(@RequestBody PreviewCommand cmd) {
        return noStore(service.preview(cmd));
    }

    @PostMapping("/broadcast")
    public ResponseEntity<ApiResponse<BatchView>> create(@RequestBody CreateCommand cmd) {
        return noStore(service.create(cmd));
    }

    @GetMapping("/broadcasts")
    public ResponseEntity<ApiResponse<List<BatchView>>> list(@RequestParam(required = false) Integer limit) {
        return noStore(service.listBatches(limit));
    }

    @GetMapping("/broadcasts/{batchId}")
    public ResponseEntity<ApiResponse<BatchView>> detail(@PathVariable String batchId) {
        return noStore(service.batchDetail(batchId));
    }

    @PostMapping("/broadcasts/{batchId}/sync")
    public ResponseEntity<ApiResponse<BatchView>> sync(@PathVariable String batchId) {
        return noStore(service.syncBatch(batchId));
    }

    @PostMapping("/broadcasts/{batchId}/tasks/{taskId}/remind")
    public ResponseEntity<ApiResponse<RemindResult>> remind(
            @PathVariable String batchId, @PathVariable String taskId) {
        return noStore(service.remindTask(batchId, taskId));
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(body));
    }
}
