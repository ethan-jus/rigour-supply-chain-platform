package com.rigour.merchant.api.v1.model;
import java.time.Instant;
import java.util.List;

public final class StoreVisitVerificationModels {
    private StoreVisitVerificationModels() {}
    public record AppealCommand(long revision,String requestId,String reason) {}
    public record Appeal(String id,String status,String reason,String originalState,String originalReason,
            Instant submittedAt,String decision,String reviewNote,Instant reviewedAt,boolean recordingReviewRequired) {}
    /** pendingReview 表示拜访异常结束待核查，与材料核验结果和员工申诉分别返回。 */
    public record Verification(String visitId,String state,String reason,long revision,boolean canAppeal,
            List<Appeal> appeals,boolean pendingReview) {}
    public record QueueRow(String storeId,String storeName,String visitId,String captureRef,String employeeCode,
            Instant visitedAt,Appeal appeal) {}
    public record Queue(List<QueueRow> items,long total,int page,int pageSize) {}
}
