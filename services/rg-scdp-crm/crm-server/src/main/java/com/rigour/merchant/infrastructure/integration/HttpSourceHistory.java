package com.rigour.merchant.infrastructure.integration;

import com.rigour.merchant.api.v1.model.SourceLink;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import com.rigour.shared.context.*;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class HttpSourceHistory implements SourceLinkStore.Orders {
    private final RestClient http;
    private final TrustedContextSigner signer;
    private final String base;

    public HttpSourceHistory(RestClient.Builder builder, TrustedContextSigner signer,
            @Value("${rigour.order.base-url:http://rigour-order-center-service}") String base) {
        http = builder.build();
        this.signer = signer;
        this.base = base;
    }

    public List<SourceLink.History> history(String region) {
        var uri = UriComponentsBuilder.fromUriString(base).path(SourceLink.HISTORY)
                .queryParam("region", "{region}").encode().buildAndExpand(region).toUri();
        var headers = OutboundContextHeaders.caller(signer, "GET", uri, AuthorizationContext.requireCurrent());
        return http.get().uri(uri).headers(h -> headers.forEach(h::set)).retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }
}
