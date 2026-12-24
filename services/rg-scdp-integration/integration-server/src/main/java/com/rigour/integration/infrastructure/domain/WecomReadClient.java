package com.rigour.integration.infrastructure.domain;

import static com.rigour.integration.api.v1.model.WecomRead.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.application.service.wecom.ReadGrantPublisher;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class WecomReadClient implements ReadGrantPublisher.Sink {
    private final RestClient client;
    private final URI target;
    private final TrustedContextSigner signer;
    public WecomReadClient(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base){
        this.client=builder.build();this.target=URI.create(base+PATH);this.signer=signer;
    }
    public Ack renew(Renewal r){
        var response=client.post().uri(target).headers(h->OutboundContextHeaders.service(signer,"POST",target,
                WecomDelivery.CLIENT,r.batch().tenant(),PERMISSION).forEach(h::set))
                .body(r).retrieve().body(new ParameterizedTypeReference<ApiResponse<Ack>>(){});
        return response!=null && "OK".equals(response.code())?response.data():null;
    }
}
