package com.rigour.merchant.infrastructure.integration;

import static com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.shared.context.OutboundContextHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/** CRM 调用 Integration 企微私域通道的签名客户端（不持有任何企微密钥）。 */
@Component
public class WecomPrivateClient {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final String baseUrl;

    public WecomPrivateClient(
            RestClient.Builder builder,
            TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base) {
        this.client = builder.build();
        this.signer = signer;
        this.baseUrl = base.replaceAll("/+$", "");
    }

    public TransferCustomerResponse transferCustomer(String tenantId, TransferCustomerRequest request) {
        return post(tenantId, TRANSFER_CUSTOMER_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微离职分配通道返回异常");
    }

    public TransferResultResponse queryTransferResult(String tenantId, TransferResultRequest request) {
        return post(tenantId, TRANSFER_RESULT_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微接替结果查询通道返回异常");
    }

    public UploadAttachmentResponse uploadAttachment(String tenantId, UploadAttachmentRequest request) {
        return post(tenantId, UPLOAD_ATTACHMENT_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微上传活动附件通道返回异常");
    }

    public GroupMsgAddResponse addGroupMsg(String tenantId, GroupMsgAddRequest request) {
        return post(tenantId, GROUPMSG_ADD_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微批量私发通道返回异常");
    }

    public GroupMsgTaskResponse getGroupMsgTask(String tenantId, GroupMsgTaskRequest request) {
        return post(tenantId, GROUPMSG_TASK_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微群发任务状态查询异常");
    }

    public GroupMsgSendResultResponse getGroupMsgSendResult(String tenantId, GroupMsgSendResultRequest request) {
        return post(tenantId, GROUPMSG_SEND_RESULT_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微群发送达明细查询异常");
    }

    public SimpleWecomResponse remindGroupMsg(String tenantId, GroupMsgRemindRequest request) {
        return post(tenantId, GROUPMSG_REMIND_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微群发催办通道返回异常");
    }

    public SimpleWecomResponse sendTextCard(String tenantId, TextCardMessageRequest request) {
        return post(tenantId, MESSAGE_TEXTCARD_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微应用卡片推送通道返回异常");
    }

    public JsApiSignatureResponse signJsApi(String tenantId, JsApiSignatureRequest request) {
        return post(tenantId, JSAPI_SIGNATURE_PATH, request,
                new ParameterizedTypeReference<>() {}, "企微 JS-SDK 签名通道返回异常");
    }

    private <T> T post(
            String tenantId,
            String path,
            Object request,
            ParameterizedTypeReference<ApiResponse<T>> typeRef,
            String errorMessage) {
        URI uri = URI.create(baseUrl + path);
        try {
            var response = client.post()
                    .uri(uri)
                    .headers(h -> OutboundContextHeaders.service(signer, "POST", uri, CRM_CLIENT, tenantId, PERMISSION)
                            .forEach(h::set))
                    .body(request)
                    .retrieve()
                    .body(typeRef);
            if (response == null || !"OK".equals(response.code()) || response.data() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, errorMessage);
            }
            return response.data();
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企微私域集成通道暂不可用，请稍后重试", ex);
        }
    }
}
