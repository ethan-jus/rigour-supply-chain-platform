package com.rigour.merchant.infrastructure.integration;

import static com.rigour.tenant.iam.api.v1.model.ReviewRoute.*;
import com.rigour.merchant.application.port.out.ReviewDispatch;
import com.rigour.shared.context.*;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class HttpReviewDirectory implements ReviewDispatch.Directory {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final Environment env;
    private final URI uri;
    public HttpReviewDirectory(RestClient.Builder builder,TrustedContextSigner signer,Environment env,
            @Value("${rigour.iam.base-url:http://rigour-tenant-iam-service}") String base){
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1500);factory.setReadTimeout(4000);
        client=builder.requestFactory(factory).build();
        this.signer=signer;this.env=env;this.uri=URI.create(base.replaceAll("/+$","")+PATH);
    }
    public String eligible(Query q){
        var key=env.getRequiredProperty(KEY);
        var headers=OutboundContextHeaders.service(signer,"POST",uri,CLIENT,q.tenant().toString(),PERMISSION);
        var seat=client.post().uri(uri).headers(h->headers.forEach(h::set)).body(request(q,key)).retrieve().body(Seat.class);
        if(!valid(q,seat,key))throw new IllegalStateException("核实分派暂不可用");
        return seat.employee().isEmpty()?null:seat.employee();
    }
}
