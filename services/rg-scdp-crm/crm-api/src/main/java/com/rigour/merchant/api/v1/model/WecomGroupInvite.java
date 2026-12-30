package com.rigour.merchant.api.v1.model;

import java.util.List;

/** 企微一键拉群任务与落地页 API 模型。 */
public final class WecomGroupInvite {
    private WecomGroupInvite() {}

    public record MemberOption(
            String employeeId,
            String userid,
            String name,
            String departmentId,
            String departmentName,
            boolean primary) {}

    public record MemberContext(
            MemberOption currentOperator,
            List<MemberOption> members) {}

    public record CustomerSummary(
            String identityId,
            String name,
            String displayId,
            String avatarUrl,
            String salesEmployeeId,
            String salesUserid,
            String salesName,
            String salesDepartmentName) {}

    public record CreateInviteCommand(
            List<String> identityIds,
            String salesUserid,
            List<String> memberUserids,
            String groupName) {}

    public record InviteView(
            String id,
            String launchToken,
            String launchUrl,
            String groupName,
            String salesEmployeeId,
            String salesUserid,
            String salesName,
            String salesDepartmentName,
            String creatorName,
            String creatorUserid,
            List<String> memberUserids,
            List<String> memberNames,
            List<CustomerSummary> customers,
            int customerCount,
            String status,
            int notifyErrcode,
            String notifyErrmsg,
            String chatId,
            long createdAt,
            Long completedAt) {}

    public record LaunchPayload(
            String id,
            String groupName,
            String salesEmployeeId,
            String salesUserid,
            String salesName,
            String salesDepartmentName,
            String creatorName,
            List<String> memberUserids,
            List<String> memberNames,
            List<String> externalUserids,
            List<CustomerSummary> customers,
            String status,
            String chatId,
            long createdAt,
            Long completedAt,
            boolean targetSales) {}

    public record SignatureCommand(String url) {}

    public record JsSdkConfig(
            String corpId,
            String agentId,
            long timestamp,
            String nonceStr,
            String corpSignature,
            String agentSignature) {}

    public record CompleteCommand(String chatId) {}
}
