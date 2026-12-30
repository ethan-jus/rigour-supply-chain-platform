package com.rigour.integration.api.controller;

import static com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.integration.infrastructure.domain.WecomPrivateGateway;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.api.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 仅限内部受信任服务（CRM）签名调用的企微私域通道控制器。 */
@RestController
public class WecomPrivateDomainController {
    private static final UUID ALLOWED_CRM_PRINCIPAL =
            UUID.nameUUIDFromBytes(("service:" + CRM_CLIENT).getBytes(StandardCharsets.UTF_8));
    private final WecomPrivateGateway gateway;

    public WecomPrivateDomainController(WecomPrivateGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping(TRANSFER_CUSTOMER_PATH)
    public ApiResponse<TransferCustomerResponse> transferCustomer(@RequestBody TransferCustomerRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.transferResignedCustomer(request));
    }

    @PostMapping(TRANSFER_RESULT_PATH)
    public ApiResponse<TransferResultResponse> transferResult(@RequestBody TransferResultRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.queryResignedTransferResult(request));
    }

    @PostMapping(UPLOAD_ATTACHMENT_PATH)
    public ApiResponse<UploadAttachmentResponse> uploadAttachment(@RequestBody UploadAttachmentRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.uploadImageAttachment(request));
    }

    @PostMapping(GROUPMSG_ADD_PATH)
    public ApiResponse<GroupMsgAddResponse> addGroupMsg(@RequestBody GroupMsgAddRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.addMsgTemplate(request));
    }

    @PostMapping(GROUPMSG_TASK_PATH)
    public ApiResponse<GroupMsgTaskResponse> groupMsgTask(@RequestBody GroupMsgTaskRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.getGroupMsgTask(request));
    }

    @PostMapping(GROUPMSG_SEND_RESULT_PATH)
    public ApiResponse<GroupMsgSendResultResponse> groupMsgSendResult(@RequestBody GroupMsgSendResultRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.getGroupMsgSendResult(request));
    }

    @PostMapping(GROUPMSG_REMIND_PATH)
    public ApiResponse<SimpleWecomResponse> remindGroupMsg(@RequestBody GroupMsgRemindRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.remindGroupMsgSend(request));
    }

    @PostMapping(MESSAGE_TEXTCARD_PATH)
    public ApiResponse<SimpleWecomResponse> sendTextCard(@RequestBody TextCardMessageRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.sendTextCard(request));
    }

    @PostMapping(JSAPI_SIGNATURE_PATH)
    public ApiResponse<JsApiSignatureResponse> jsApiSignature(@RequestBody JsApiSignatureRequest request) {
        requireTrustedCrmService();
        return ApiResponse.success(gateway.signJsApi(request));
    }

    private static void requireTrustedCrmService() {
        var actor = AuthorizationContext.requireCurrent();
        if (!"SERVICE".equals(actor.principalScope())
                || actor.tenantId() == null
                || !ALLOWED_CRM_PRINCIPAL.equals(actor.principalId())
                || !actor.permissions().contains(PERMISSION)) {
            throw new AuthorizationDeniedException(PERMISSION);
        }
    }
}
