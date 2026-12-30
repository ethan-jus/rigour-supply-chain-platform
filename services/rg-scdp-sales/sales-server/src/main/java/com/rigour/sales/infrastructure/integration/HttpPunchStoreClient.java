package com.rigour.sales.infrastructure.integration;

import static com.rigour.merchant.api.v1.model.PunchStoreReferences.*;

import com.rigour.sales.application.port.out.PunchStoreClient;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.OutboundContextHeaders;
import com.rigour.shared.context.TrustedContextSigner;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpPunchStoreClient implements PunchStoreClient {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final URI endpoint;
    public HttpPunchStoreClient(RestClient.Builder builder, TrustedContextSigner signer,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base) {
        this.signer = signer;
        this.endpoint = URI.create(base.replaceAll("/+$","") + PATH);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(800));
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.client = builder.requestFactory(factory).build();
    }

    @Override
    public List<Match> lookup(List<Point> points) {
        var caller = AuthorizationContext.requireCurrent();
        var response = client.post().uri(endpoint)
                .headers(h -> OutboundContextHeaders.caller(signer,"POST",endpoint,caller).forEach(h::set))
                .body(points).retrieve().body(new ParameterizedTypeReference<ApiResponse<List<Match>>>() {});
        return response != null && "OK".equals(response.code()) && response.data() != null ? response.data() : List.of();
    }
}
