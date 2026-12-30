package com.rigour.merchant.api.v1.model;

import java.util.List;

/** 企微批量私发消息 API 模型。 */
public final class WecomBroadcast {
    private WecomBroadcast() {}

    public record UploadImageCommand(
            String filename,
            String contentType,
            String base64Content) {}

    public record UploadImageResult(
            String mediaId,
            String filename,
            Long createdAt) {}

    public record AudienceFilter(
            String view,
            String keyword,
            String relationState,
            String departmentId,
            String employeeId,
            String addedFrom,
            String addedTo) {}

    public record PreviewCommand(
            String mode,
            List<String> identityIds,
            AudienceFilter filter,
            Boolean deduplicateByCustomer) {}

    public record SenderSummary(
            String employeeId,
            String userid,
            String name,
            String departmentName,
            int customerCount) {}

    public record CustomerPreview(
            String identityId,
            String name,
            String displayId,
            String avatarUrl,
            String senderName,
            String senderDepartmentName) {}

    public record PreviewResult(
            int matchedCustomerCount,
            int deliverableCustomerCount,
            int skippedCount,
            int senderCount,
            List<SenderSummary> senders,
            List<CustomerPreview> sampleCustomers) {}

    public record CreateCommand(
            String title,
            String mode,
            List<String> identityIds,
            AudienceFilter filter,
            Boolean deduplicateByCustomer,
            String textContent,
            String imageMediaId,
            String imageFilename,
            String linkTitle,
            String linkDesc,
            String linkUrl,
            String linkPicUrl) {}

    public record RecipientView(
            String id,
            String identityId,
            String customerName,
            String displayId,
            String senderUserid,
            String deliveryStatus,
            Long sendTime,
            Long lastSyncedAt) {}

    public record TaskView(
            String id,
            String senderEmployeeId,
            String senderUserid,
            String senderName,
            String senderDepartmentName,
            String msgid,
            int customerCount,
            int submitErrcode,
            String submitErrmsg,
            String sendStatus,
            Long sentTime,
            int deliveredCount,
            int undeliveredCount,
            int deletedCount,
            int limitCount,
            int remindCount,
            Long lastRemindedAt,
            Long lastSyncedAt) {}

    public record BatchView(
            String id,
            String title,
            String textContent,
            String imageMediaId,
            String imageFilename,
            String linkTitle,
            String linkDesc,
            String linkUrl,
            String linkPicUrl,
            String targetMode,
            int totalCustomers,
            int totalSenders,
            int acceptedSenders,
            int failedSenders,
            int sentSenders,
            int deliveredCustomers,
            int undeliveredCustomers,
            int deletedCustomers,
            int limitCustomers,
            int newlyDetectedDeleted,
            String operatorName,
            long createdAt,
            List<TaskView> tasks,
            List<RecipientView> deletedRecipients) {}

    public record RemindResult(
            String taskId,
            int errcode,
            String errmsg,
            int remindCount,
            Long lastRemindedAt) {}
}
