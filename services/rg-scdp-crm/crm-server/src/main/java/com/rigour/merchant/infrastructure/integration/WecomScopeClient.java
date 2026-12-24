package com.rigour.merchant.infrastructure.integration;

import static com.rigour.integration.api.v1.model.WecomScope.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Used by the versioned S3-2 writer only. Never called from store list/detail queries. */
@Component
public final class WecomScopeClient implements com.rigour.merchant.application.port.out.WecomFence.Resolver {
    private final boolean enabled;
    private final URI uri;
    private final RestClient client;
    private final TrustedContextSigner signer;

    public WecomScopeClient(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base,
            @Value("${crm.wecom.scope-enabled:false}") boolean enabled) {
        this.client=builder.build();this.signer=signer;this.uri=URI.create(base+RESOLVE);this.enabled=enabled;
    }
    public boolean allows(Request q) {return resolve(q)!=null;}
    @Override public Decision resolve(Request q) {
        if (!enabled || q==null || q.generation()<=0 || q.bindingRevision()<=0) return null;
        try {
            var response=client.post().uri(uri).headers(h->OutboundContextHeaders.service(signer,"POST",uri,CRM,
                    q.tenantId(),PERMISSION).forEach(h::set)).body(q)
                    .retrieve().body(new ParameterizedTypeReference<ApiResponse<Decision>>(){});
            return response!=null && "OK".equals(response.code()) && valid(q,response.data(),Instant.now())?response.data():null;
        } catch (RuntimeException unavailable) {return null;}
    }
    static boolean valid(Request q,Decision d,Instant now){
        return d!=null && d.allowed() && !d.paused() && q.equals(d.subject()) && d.lastSuccessRun()!=null
                && q.generation()==d.generation() && q.bindingRevision()==d.bindingRevision()
                && d.observedAt()!=null && !d.observedAt().isAfter(now) && d.observedAt().isAfter(now.minusSeconds(900))
                && d.expiresAt()!=null && d.expiresAt().isAfter(now) && !d.expiresAt().isAfter(now.plusSeconds(30));
    }
}
