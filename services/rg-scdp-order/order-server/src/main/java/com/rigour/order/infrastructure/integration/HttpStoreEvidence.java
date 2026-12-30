package com.rigour.order.infrastructure.integration;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.order.application.port.out.StoreRehearsal;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.StateConflictException;
import java.net.URI;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

@Component
public class HttpStoreEvidence implements StoreRehearsal.Evidence {
    private final RestClient http;
    private final TrustedContextSigner signer;
    private final URI crm, bi;

    public HttpStoreEvidence(RestClient.Builder builder, TrustedContextSigner signer,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String crm,
            @Value("${rigour.bi.base-url:http://rigour-analytics-bi-service}") String bi) {
        http = builder.build();
        this.signer = signer;
        this.crm = URI.create(crm.replaceAll("/+$","") + DIRECTORY);
        this.bi = URI.create(bi.replaceAll("/+$","") + BASIS);
    }

    public Directory directory() {
        var headers = OutboundContextHeaders.caller(signer,"GET",crm,AuthorizationContext.requireCurrent());
        try {
            return Objects.requireNonNull(http.get().uri(crm).headers(h -> headers.forEach(h::set))
                    .retrieve().body(Directory.class));
        } catch (HttpClientErrorException.Forbidden denied) {
            throw new AuthorizationDeniedException(SOURCE_READ);
        } catch (RestClientException unavailable) {
            throw new StateConflictException("门店试点范围暂不可用，请稍后重试");
        }
    }

    public Basis basis(FactIds ids) {
        String tenant = AuthorizationContext.requireCurrent().tenantId().toString();
        var headers = OutboundContextHeaders.service(signer,"POST",bi,ORDER_SERVICE,tenant,BASIS_READ);
        try {
            return Objects.requireNonNull(http.post().uri(bi).headers(h -> headers.forEach(h::set))
                    .body(ids).retrieve().body(Basis.class));
        } catch (RestClientException unavailable) {
            throw new StateConflictException("报表历史依据暂不可用，请稍后重新核对");
        }
    }
}
