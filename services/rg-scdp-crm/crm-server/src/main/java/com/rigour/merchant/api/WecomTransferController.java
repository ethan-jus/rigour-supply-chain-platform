package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.WecomTransfer.*;
import com.rigour.merchant.application.service.WecomTransferService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 企微离职待分配客户管理与批量分配接口（受 crm:wecom-customer:transfer 强权限保护）。 */
@RestController
@RequestMapping("/api/v1/crm/wecom/customers")
public class WecomTransferController {
    private final WecomTransferService service;

    public WecomTransferController(WecomTransferService service) {
        this.service = service;
    }

    @GetMapping("/unassigned/context")
    public ResponseEntity<ApiResponse<UnassignedContext>> unassignedContext() {
        return noStore(service.context());
    }

    @PostMapping("/unassigned/transfer")
    public ResponseEntity<ApiResponse<TransferBatchView>> transfer(@RequestBody TransferCommand command) {
        return noStore(service.transfer(command));
    }

    @GetMapping("/transfers")
    public ResponseEntity<ApiResponse<List<TransferBatchView>>> listBatches(
            @RequestParam(required = false) Integer limit) {
        return noStore(service.listBatches(limit));
    }

    @GetMapping("/transfers/{batchId}")
    public ResponseEntity<ApiResponse<TransferBatchView>> batchDetail(@PathVariable String batchId) {
        return noStore(service.batchDetail(batchId));
    }

    @PostMapping("/transfers/{batchId}/sync")
    public ResponseEntity<ApiResponse<TransferBatchView>> syncBatch(@PathVariable String batchId) {
        return noStore(service.syncBatch(batchId));
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(body));
    }
}
