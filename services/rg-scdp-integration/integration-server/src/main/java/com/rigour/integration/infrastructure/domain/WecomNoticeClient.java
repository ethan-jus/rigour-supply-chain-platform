package com.rigour.integration.infrastructure.domain;

import static com.rigour.integration.api.v1.model.WecomDelivery.*;
import com.rigour.integration.application.service.wecom.EventDispatcher.NoticeClient;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class WecomNoticeClient implements NoticeClient {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final URI uri;
    public WecomNoticeClient(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base){
        this.client=builder.build();this.signer=signer;uri=URI.create(base+NOTIFY);
    }
    public boolean send(Notice notice){
        try{
            var result=client.post().uri(uri).headers(h->OutboundContextHeaders.service(signer,"POST",uri,CLIENT,
                    notice.tenantId(),PERMISSION).forEach(h::set)).body(notice).retrieve()
                    .body(new ParameterizedTypeReference<ApiResponse<Notice>>(){});
            return result!=null && "OK".equals(result.code()) && notice.equals(result.data());
        }catch(RuntimeException unavailable){return false;}
    }
}
