package com.rigour.merchant.infrastructure.integration;

import static com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.merchant.application.port.out.PersonLinkStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.StateConflictException;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpPersonLinkCheck implements PersonLinkStore.Verifier {
    private final URI endpoint;
    private final RestClient http;
    private final TrustedContextSigner signer;
    public HttpPersonLinkCheck(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base){
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);factory.setReadTimeout(8000);
        http=builder.requestFactory(factory).build();
        endpoint=URI.create(base.replaceAll("/+$","")+CHECK);
        this.signer=signer;
    }
    public Receipt send(Envelope body){
        try{
            var headers=OutboundContextHeaders.service(signer,"POST",endpoint,
                    com.rigour.integration.api.v1.model.WecomScope.CRM,body.tenant(),VERIFY);
            var result=http.post().uri(endpoint).headers(h->headers.forEach(h::set)).body(body).retrieve()
                    .body(new ParameterizedTypeReference<ApiResponse<Receipt>>(){});
            if(result!=null && "OK".equals(result.code()))return result.data();
        }catch(RuntimeException unavailable){/* Never propagate remote payloads. */}
        throw new StateConflictException("企微关系暂时无法核验，请稍后重试");
    }
}
