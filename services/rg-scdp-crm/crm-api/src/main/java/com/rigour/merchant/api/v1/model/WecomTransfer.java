package com.rigour.merchant.api.v1.model;

import java.util.List;

/** 企微离职客户分配 API 模型。 */
public final class WecomTransfer {
    private WecomTransfer() {}

    public record DepartedOwner(
            String handoverUserid,
            String handoverName,
            String employeeCode,
            String departmentId,
            String departmentName,
            long dimissionTime,
            int totalCount,
            int pureCount,
            int inProgressCount) {}

    public record TakeoverAccount(
            String employeeId,
            String employeeName,
            String departmentId,
            String departmentName,
            String userid,
            boolean primary) {}

    public record UnassignedContext(
            List<DepartedOwner> departedOwners,
            List<TakeoverAccount> takeoverAccounts) {}

    public record TransferCommand(
            String mode,
            List<String> identityIds,
            String handoverUserid,
            List<String> takeoverUserids,
            boolean skipExistingSales) {}

    public record TransferItemView(
            String id,
            String identityId,
            String customerName,
            String displayId,
            String handoverUserid,
            String handoverName,
            String handoverDepartmentName,
            String takeoverEmployeeId,
            String takeoverUserid,
            String takeoverName,
            String takeoverDepartmentName,
            String status,
            int errcode,
            String errmsg,
            Long takeoverTime,
            long createdAt,
            Long lastSyncedAt) {}

    public record TransferBatchView(
            String id,
            String mode,
            String handoverUserid,
            boolean skipExistingSales,
            int totalCount,
            int acceptedCount,
            int failedCount,
            int completedCount,
            int waitingCount,
            int rejectedCount,
            String operatorName,
            long createdAt,
            List<TransferItemView> items) {}
}
