package com.rigour.merchant.infrastructure.integration;

import com.rigour.merchant.api.v1.model.StoreHistoryFact;
import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft;
import com.rigour.merchant.api.v1.model.TemporaryCheckinHistoryModels.*;
import com.rigour.merchant.application.port.out.SalesStoreHistory;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.*;
import com.rigour.shared.core.exception.BusinessException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class HttpSalesStoreHistory implements SalesStoreHistory {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final String base;
    public HttpSalesStoreHistory(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.sales.base-url:http://rigour-sales-work-service}") String base) {
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));factory.setReadTimeout(Duration.ofSeconds(10));
        this.client=builder.requestFactory(factory).build();this.signer=signer;this.base=base;
    }
    private <T> T read(String tenant,ParameterizedTypeReference<ApiResponse<T>> type,String... parts) {
        URI uri=UriComponentsBuilder.fromUriString(base).pathSegment("internal","v1","sales","store-history")
                .pathSegment(parts).build().encode().toUri();
        var call=client.get().uri(uri);
        var result=call.headers(h->OutboundContextHeaders.service(signer,"GET",uri,
                "rigour-merchant-crm-service",tenant,"sales:store-history:read").forEach(h::set)).retrieve().body(type);
        if(result==null || !"OK".equals(result.code()) || result.data()==null) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        return result.data();
    }
    public List<StoreHistoryFact> history(String tenant,String store) {
        return read(tenant,new ParameterizedTypeReference<>(){},store);
    }
    public Draft draft(String tenant,String store,String visit) {
        return read(tenant,new ParameterizedTypeReference<>(){},store,visit,"draft");
    }
    public List<Entry> files(String tenant,String store) {
        return read(tenant,new ParameterizedTypeReference<>(){},store,"historical-files");
    }
    public MediaSource media(String tenant,String store,String visit,String attachment) {
        return read(tenant,new ParameterizedTypeReference<>(){},store,"historical-files",visit,attachment);
    }
}
