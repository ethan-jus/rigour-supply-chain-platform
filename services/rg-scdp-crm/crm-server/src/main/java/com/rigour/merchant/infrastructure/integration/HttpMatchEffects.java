package com.rigour.merchant.infrastructure.integration;

import com.rigour.merchant.api.v1.model.PersonLink.*;
import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.application.port.out.MatchEffects;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpMatchEffects implements MatchEffects.Gateway {
    private final URI endpoint;
    private final RestClient http;
    private final TrustedContextSigner signer;
    public HttpMatchEffects(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.sales.base-url:http://rigour-sales-work-service}") String base){
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);factory.setReadTimeout(8000);
        http=builder.requestFactory(factory).build();
        endpoint=URI.create(base.replaceAll("/+$","")+SALES);
        this.signer=signer;
    }
    public Receipt refresh(Envelope body){
        try{
            var headers=OutboundContextHeaders.service(signer,"POST",endpoint,
                    com.rigour.integration.api.v1.model.WecomScope.CRM,body.tenant(),RECEIVE);
            return http.post().uri(endpoint).headers(h->headers.forEach(h::set)).body(body).retrieve().body(Receipt.class);
        }catch(RuntimeException unavailable){/* Never propagate remote payloads. */}
        throw new StateConflictException("展示刷新尚未确认，请稍后重试");
    }
}
