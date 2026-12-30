package com.rigour.integration.api.v1.model;

import java.util.List;

/** 企微私域官方 API 通道契约（供 CRM 经签名内部调用，不向业务服务暴露企微密钥）。 */
public final class WecomPrivateDomain {
    public static final String TRANSFER_CUSTOMER_PATH = "/internal/v1/integration/wecom/resigned/transfer-customer";
    public static final String TRANSFER_RESULT_PATH = "/internal/v1/integration/wecom/resigned/transfer-result";
    public static final String UPLOAD_ATTACHMENT_PATH = "/internal/v1/integration/wecom/media/upload-attachment";
    public static final String GROUPMSG_ADD_PATH = "/internal/v1/integration/wecom/groupmsg/add";
    public static final String GROUPMSG_TASK_PATH = "/internal/v1/integration/wecom/groupmsg/task";
    public static final String GROUPMSG_SEND_RESULT_PATH = "/internal/v1/integration/wecom/groupmsg/send-result";
    public static final String GROUPMSG_REMIND_PATH = "/internal/v1/integration/wecom/groupmsg/remind";
    public static final String MESSAGE_TEXTCARD_PATH = "/internal/v1/integration/wecom/message/textcard";
    public static final String JSAPI_SIGNATURE_PATH = "/internal/v1/integration/wecom/jsapi/signature";

    public static final String PERMISSION = "integration:wecom:private-write";
    public static final String CRM_CLIENT = "rigour-crm";

    private WecomPrivateDomain() {}

    public record TransferCustomerRequest(
            String handoverUserid,
            String takeoverUserid,
            List<String> externalUserids) {}

    public record TransferCustomerItem(
            String externalUserid,
            int errcode,
            String errmsg) {}

    public record TransferCustomerResponse(
            int errcode,
            String errmsg,
            List<TransferCustomerItem> customers) {}

    public record TransferResultRequest(
            String handoverUserid,
            String takeoverUserid,
            String cursor) {}

    public record TransferResultItem(
            String externalUserid,
            int status,
            Long takeoverTime) {}

    public record TransferResultResponse(
            int errcode,
            String errmsg,
            List<TransferResultItem> customers,
            String nextCursor) {}

    public record UploadAttachmentRequest(
            String filename,
            String contentType,
            String base64Content) {}

    public record UploadAttachmentResponse(
            int errcode,
            String errmsg,
            String mediaId,
            Long createdAt) {}

    public record LinkAttachment(
            String title,
            String picUrl,
            String desc,
            String url) {}

    public record GroupMsgAddRequest(
            String sender,
            List<String> externalUserids,
            String textContent,
            String imageMediaId,
            LinkAttachment link) {}

    public record GroupMsgAddResponse(
            int errcode,
            String errmsg,
            String msgid,
            List<String> failList) {}

    public record GroupMsgTaskRequest(
            String msgid,
            String cursor) {}

    public record GroupMsgTaskItem(
            String userid,
            int status,
            Long sendTime) {}

    public record GroupMsgTaskResponse(
            int errcode,
            String errmsg,
            List<GroupMsgTaskItem> tasks,
            String nextCursor) {}

    public record GroupMsgSendResultRequest(
            String msgid,
            String userid,
            String cursor) {}

    public record GroupMsgSendResultItem(
            String externalUserid,
            String userid,
            int status,
            Long sendTime) {}

    public record GroupMsgSendResultResponse(
            int errcode,
            String errmsg,
            List<GroupMsgSendResultItem> sendList,
            String nextCursor) {}

    public record GroupMsgRemindRequest(String msgid) {}

    public record SimpleWecomResponse(int errcode, String errmsg) {}

    public record TextCardMessageRequest(
            List<String> toUsers,
            String title,
            String description,
            String url,
            String btnText) {}

    public record JsApiSignatureRequest(String url) {}

    public record JsApiSignatureResponse(
            String corpId,
            String agentId,
            long timestamp,
            String nonceStr,
            String corpSignature,
            String agentSignature) {}
}
