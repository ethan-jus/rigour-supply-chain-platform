package com.rigour.integration.infrastructure.domain;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class WecomPrivateGatewayTest {
    @SuppressWarnings("unchecked")
    private HttpResponse<byte[]> ok(String json) {
        HttpResponse<byte[]> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(200);
        when(resp.body()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        return resp;
    }

    @Test
    @SuppressWarnings("unchecked")
    void cachesTokenAndRefreshesOnExpiryAndTranslatesPerCustomerErrcodes() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var r1 = ok("{\"errcode\":0,\"access_token\":\"tok1\",\"expires_in\":7200}");
        var r2 = ok("{\"errcode\":42001,\"errmsg\":\"access_token expired\"}");
        var r3 = ok("{\"errcode\":0,\"access_token\":\"tok2\",\"expires_in\":7200}");
        var r4 = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"customer\":[{\"external_userid\":\"ext1\",\"errcode\":0},{\"external_userid\":\"ext2\",\"errcode\":40099}]}");
        var r5 = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"customer\":[{\"external_userid\":\"ext1\",\"status\":1,\"takeover_time\":1767000000}],\"next_cursor\":\"c2\"}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(r1, r2, r3, r4, r5);

        var gw = new WecomPrivateGateway(http, "https://qyapi.weixin.qq.com/cgi-bin/", "corp1", "sec1");
        var res = gw.transferResignedCustomer(new TransferCustomerRequest("LiangHuiMing", "GaoJinXing", List.of("ext1", "ext2")));
        assertThat(res.errcode()).isZero();
        assertThat(res.customers()).hasSize(2);
        assertThat(res.customers().get(0).errcode()).isZero();
        assertThat(res.customers().get(1).errcode()).isEqualTo(40099);
        assertThat(res.customers().get(1).errmsg()).contains("客户数量已达上限");

        var result = gw.queryResignedTransferResult(new TransferResultRequest("LiangHuiMing", "GaoJinXing", null));
        assertThat(result.errcode()).isZero();
        assertThat(result.nextCursor()).isEqualTo("c2");
        assertThat(result.customers()).hasSize(1);
        assertThat(result.customers().getFirst().status()).isEqualTo(1);
        assertThat(result.customers().getFirst().takeoverTime()).isEqualTo(1767000000000L);
        verify(http, times(5)).send(any(), any());
    }

    @Test
    void validatesBatchSize() {
        var gw = new WecomPrivateGateway(mock(HttpClient.class), "https://qyapi.weixin.qq.com/cgi-bin/", "corp1", "sec1");
        assertThatThrownBy(() -> gw.transferResignedCustomer(new TransferCustomerRequest("a", "b", List.of())))
                .isInstanceOf(RequestValidationException.class);
        var tooMany = java.util.Collections.nCopies(101, "ext");
        assertThatThrownBy(() -> gw.transferResignedCustomer(new TransferCustomerRequest("a", "b", tooMany)))
                .isInstanceOf(RequestValidationException.class);
    }

    @Test
    void outboundServiceHeaderPrincipalMatchesControllerExpectation() {
        var props = new com.rigour.shared.context.ContextTrustProperties();
        props.setActiveKeyId("k1");
        props.setKeysBase64(java.util.Map.of("k1", java.util.Base64.getEncoder().encodeToString(new byte[32])));
        var signer = new com.rigour.shared.context.TrustedContextSigner(props);
        var headers = com.rigour.shared.context.OutboundContextHeaders.service(
                signer, "POST", java.net.URI.create("http://integration" + com.rigour.integration.api.v1.model.WecomPrivateDomain.GROUPMSG_ADD_PATH),
                com.rigour.integration.api.v1.model.WecomPrivateDomain.CRM_CLIENT,
                java.util.UUID.randomUUID().toString(),
                com.rigour.integration.api.v1.model.WecomPrivateDomain.PERMISSION);
        var expectedPrincipal = java.util.UUID.nameUUIDFromBytes(
                ("service:" + com.rigour.integration.api.v1.model.WecomPrivateDomain.CRM_CLIENT).getBytes(StandardCharsets.UTF_8)).toString();
        assertThat(headers.get(com.rigour.shared.context.RequestHeaders.PRINCIPAL_ID))
                .isEqualTo(expectedPrincipal);
        assertThat(headers.get(com.rigour.shared.context.RequestHeaders.PERMISSIONS))
                .isEqualTo(com.rigour.integration.api.v1.model.WecomPrivateDomain.PERMISSION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void supportsUploadBroadcastRemindTextCardAndCachedJsApiSignature() throws Exception {
        HttpClient http = mock(HttpClient.class);
        var tok = ok("{\"errcode\":0,\"access_token\":\"tok1\",\"expires_in\":7200}");
        var uploadResp = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"media_id\":\"3MEDIA_ID_1\",\"created_at\":1767000100}");
        var addResp = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"msgid\":\"msg_001\",\"fail_list\":[\"ext_bad\"]}");
        var taskResp = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"task_list\":[{\"userid\":\"SaleA\",\"status\":2,\"send_time\":1767000200}]}");
        var sendResp = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"send_list\":[{\"external_userid\":\"ext1\",\"userid\":\"SaleA\",\"status\":1,\"send_time\":1767000210},{\"external_userid\":\"ext2\",\"userid\":\"SaleA\",\"status\":2}]}");
        var remindResp = ok("{\"errcode\":84069,\"errmsg\":\"remind limit\"}");
        var cardResp = ok("{\"errcode\":0,\"errmsg\":\"ok\"}");
        var corpTicket = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"ticket\":\"corp_t1\",\"expires_in\":7200}");
        var agentTicket = ok("{\"errcode\":0,\"errmsg\":\"ok\",\"ticket\":\"agent_t1\",\"expires_in\":7200}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(tok, uploadResp, addResp, taskResp, sendResp, remindResp, cardResp, corpTicket, agentTicket);

        var gw = new WecomPrivateGateway(http, "https://qyapi.weixin.qq.com/cgi-bin/", "corp1", "1000002", "sec1");
        String pngBase64 = java.util.Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

        var up = gw.uploadImageAttachment(new UploadAttachmentRequest("promo.png", "image/png", pngBase64));
        assertThat(up.errcode()).isZero();
        assertThat(up.mediaId()).isEqualTo("3MEDIA_ID_1");

        var added = gw.addMsgTemplate(new GroupMsgAddRequest(
                "SaleA", List.of("ext1", "ext2"), "年底促销活动开始啦", "3MEDIA_ID_1",
                new LinkAttachment("活动详情", "https://scm.wpbsaedu.cn/a.png", "满减优惠", "https://scm.wpbsaedu.cn/promo")));
        assertThat(added.errcode()).isZero();
        assertThat(added.msgid()).isEqualTo("msg_001");
        assertThat(added.failList()).containsExactly("ext_bad");

        var tasks = gw.getGroupMsgTask(new GroupMsgTaskRequest("msg_001", null));
        assertThat(tasks.tasks()).hasSize(1);
        assertThat(tasks.tasks().getFirst().status()).isEqualTo(2);

        var sends = gw.getGroupMsgSendResult(new GroupMsgSendResultRequest("msg_001", "SaleA", null));
        assertThat(sends.sendList()).hasSize(2);
        assertThat(sends.sendList().get(1).status()).isEqualTo(2);

        var reminded = gw.remindGroupMsgSend(new GroupMsgRemindRequest("msg_001"));
        assertThat(reminded.errcode()).isEqualTo(84069);
        assertThat(reminded.errmsg()).contains("最多催办 3 次");

        var card = gw.sendTextCard(new TextCardMessageRequest(
                List.of("SaleA"), "一键拉群", "请点击建群", "https://scm.wpbsaedu.cn/wecom/group-launch/abc", "立即建群"));
        assertThat(card.errcode()).isZero();

        var sig1 = gw.signJsApi(new JsApiSignatureRequest("https://scm.wpbsaedu.cn/wecom/group-launch/abc#hash"));
        var sig2 = gw.signJsApi(new JsApiSignatureRequest("https://scm.wpbsaedu.cn/wecom/group-launch/abc"));
        assertThat(sig1.corpId()).isEqualTo("corp1");
        assertThat(sig1.agentId()).isEqualTo("1000002");
        assertThat(sig1.corpSignature()).hasSize(40);
        assertThat(sig1.agentSignature()).hasSize(40);
        assertThat(sig2.corpSignature()).hasSize(40);
        // 第二次签名应复用已缓存的 corpTicket 与 agentTicket，总 HTTP 调用次数恰好 9 次
        verify(http, times(9)).send(any(), any());
    }
}
