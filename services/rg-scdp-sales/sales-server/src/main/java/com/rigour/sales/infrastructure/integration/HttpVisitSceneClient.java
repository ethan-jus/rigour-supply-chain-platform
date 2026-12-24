package com.rigour.sales.infrastructure.integration;

import com.rigour.sales.application.port.out.VisitSceneClient;
import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

@Component
public class HttpVisitSceneClient implements VisitSceneClient {
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final Environment env;
    private final URI integration,crm;
    private final ObjectMapper json=new ObjectMapper();
    public HttpVisitSceneClient(RestClient.Builder builder,TrustedContextSigner signer,Environment env,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String integration,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String crm){
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);factory.setReadTimeout(12000);
        client=builder.requestFactory(factory).build();
        this.signer=signer;this.env=env;
        this.integration=URI.create(integration.replaceAll("/+$","")+PATH);
        this.crm=URI.create(crm.replaceAll("/+$","")+CRM);
    }
    private <T> T send(URI uri,String path,String tenant,Object body,ParameterizedTypeReference<ApiResponse<T>> type){
        try{
            var headers=path.equals(PATH)?OutboundContextHeaders.service(signer,"POST",uri,SALES,tenant,PERMISSION):
                    OutboundContextHeaders.caller(signer,"POST",uri,AuthorizationContext.requireCurrent());
            var bytes=RecordEnvelope.seal(env.getRequiredProperty("WECOM_SCENE_TRANSPORT_KEY"),path+tenant,json.writeValueAsBytes(body));
            var response=client.post().uri(uri).headers(h->headers.forEach(h::set)).body(new Encrypted(bytes)).retrieve().body(type);
            if(response!=null && "OK".equals(response.code()) && response.data()!=null)return response.data();
        }catch(RuntimeException unavailable){/* Never propagate response bodies or protected upstream URLs. */}
        throw new StateConflictException("企微权限或服务暂不可用，请在企微中主动扫码");
    }
    public Answer send(Call c){return send(integration,PATH,c.visit().tenant(),c,new ParameterizedTypeReference<>(){});}
    public Page lookup(Lookup l){return send(crm,CRM,l.call().visit().tenant(),l,new ParameterizedTypeReference<>(){});}
}
