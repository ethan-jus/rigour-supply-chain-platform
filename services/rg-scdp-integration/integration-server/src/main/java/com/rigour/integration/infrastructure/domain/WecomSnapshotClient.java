package com.rigour.integration.infrastructure.domain;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.application.service.wecom.SnapshotSync;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class WecomSnapshotClient implements SnapshotSync.Sink {
    private final RestClient client;
    private final String base;
    private final TrustedContextSigner signer;
    private final Environment env;
    public WecomSnapshotClient(RestClient.Builder builder,TrustedContextSigner signer,Environment env,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base){
        client=builder.build();this.base=base;this.signer=signer;this.env=env;
    }
    @Override public Reply send(Call c){
        var target=URI.create(base+PATH+c.step().name().toLowerCase(Locale.ROOT));
        var response=client.post().uri(target).headers(h->OutboundContextHeaders.service(signer,"POST",target,
                WecomDelivery.CLIENT,c.run().tenant(),WRITE).forEach(h::set))
                .body(c).retrieve().body(new ParameterizedTypeReference<ApiResponse<Signed>>(){});
        if(response==null || !"OK".equals(response.code()))throw new IllegalStateException("NO_RECEIPT");
        return verify(c,response.data(),env.getRequiredProperty("WECOM_SNAPSHOT_RECEIPT_KEY"));
    }
}
