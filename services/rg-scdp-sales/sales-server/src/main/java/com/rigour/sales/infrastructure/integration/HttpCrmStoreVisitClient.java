package com.rigour.sales.infrastructure.integration;
import com.rigour.sales.application.port.out.CrmStoreVisitClient;
import com.rigour.merchant.api.v1.model.StoreWorkModels.*;
import com.rigour.merchant.api.v1.model.StoreVisitCaptureModels.Context;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Overview;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Page;
import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.Summary;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import org.springframework.http.HttpStatusCode;
import com.rigour.shared.core.exception.StateConflictException;
import java.net.URI;
import java.time.LocalDate;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
@Component
public class HttpCrmStoreVisitClient implements CrmStoreVisitClient {
    private final RestClient client;private final TrustedContextSigner signer;private final String base;
    public HttpCrmStoreVisitClient(RestClient.Builder builder,TrustedContextSigner signer,@Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base){
        var factory=new SimpleClientHttpRequestFactory();factory.setConnectTimeout(Duration.ofSeconds(3));factory.setReadTimeout(Duration.ofSeconds(10));
        client=builder.requestFactory(factory).defaultStatusHandler(HttpStatusCode::is4xxClientError,(request,response)->{
            int status=response.getStatusCode().value();
            ErrorCode code=switch(status){case 400 -> ErrorCode.BAD_REQUEST;case 403 -> ErrorCode.FORBIDDEN;case 404 -> ErrorCode.NOT_FOUND;case 409 -> ErrorCode.CONFLICT;default -> ErrorCode.SERVICE_UNAVAILABLE;};
            if(status==409){
                try{var body=new tools.jackson.databind.ObjectMapper().readTree(response.getBody());
                    String bodyCode=body.path("code").asText();
                    if(ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS.getCode().equals(bodyCode))code=ErrorCode.CRM_STORE_VISIT_OUTSIDE_RADIUS;
                    else if(ErrorCode.CRM_STORE_OWNERSHIP_CHANGED.getCode().equals(bodyCode))code=ErrorCode.CRM_STORE_OWNERSHIP_CHANGED;
                    else if(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT.getCode().equals(bodyCode))code=ErrorCode.LOCATION_ACCURACY_INSUFFICIENT;
                    else if(ErrorCode.CONFLICT.getCode().equals(bodyCode)) {
                        String detail=body.path("message").asText();
                        if(!detail.isBlank() && detail.length()<=200 && !detail.contains("\n")) throw new StateConflictException(detail);
                    }
                }catch(StateConflictException conflict){throw conflict;}
                catch(RuntimeException ignored){/* Unknown upstream bodies use the safe status message. */}
            }
            throw new BusinessException(code);
        }).build();this.signer=signer;this.base=base.replaceAll("/+$","");
    }
    private org.springframework.web.util.UriComponentsBuilder ownQuery(LocalDate from, LocalDate to) {
        return org.springframework.web.util.UriComponentsBuilder.fromUriString(base + "/api/v1/crm/store-visits/me")
                .queryParam("from", from).queryParam("to", to);
    }
    private <T> T readOwn(URI uri, ParameterizedTypeReference<ApiResponse<T>> type) {
        var response = client.get().uri(uri)
                .headers(h -> OutboundContextHeaders.caller(signer, "GET", uri, AuthorizationContext.requireCurrent()).forEach(h::set))
                .retrieve().body(type);
        if (response == null || !"OK".equals(response.code()) || response.data() == null)
            throw new StateConflictException("拜访事实查询暂不可用");
        return response.data();
    }
    @Override public Overview ownVisitOverview(LocalDate from, LocalDate to) {
        var uri = ownQuery(from, to).queryParam("summaryOnly", true).build().encode().toUri();
        // 先检查原始计数，避免反序列化到 long 时将上游缺项或小数默认为零或截断。
        var summary = readOwn(uri, new ParameterizedTypeReference<ApiResponse<JsonNode>>() {}).path("summary");
        long total = visitCount(summary, "totalVisitCount");
        long effective = visitCount(summary, "effectiveVisitCount");
        long first = visitCount(summary, "firstVisitCount");
        if (effective > total || first > total) throw new StateConflictException("拜访统计暂不可用");
        return new Overview(new Summary(total, effective, first));
    }
    private static long visitCount(JsonNode summary, String field) {
        var value = summary.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0)
            throw new StateConflictException("拜访统计暂不可用");
        return value.longValue();
    }
    @Override public Page ownVisits(LocalDate from, LocalDate to, String kind, String status, String keyword, int page, int size) {
        var uri = ownQuery(from, to).queryParam("kind", kind).queryParam("status", status)
                .queryParam("keyword", keyword == null ? "" : keyword).queryParam("page", page)
                .queryParam("size", size).build().encode().toUri();
        return readOwn(uri, new ParameterizedTypeReference<ApiResponse<Page>>() {});
    }
    public com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted validateFieldwork(String store,String visit,com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft draft){
        var uri=URI.create(base+"/api/v1/crm/stores/"+store+"/visits/"+visit+"/fieldwork/validate?includeEmail=true");
        var r=client.post().uri(uri).headers(h->OutboundContextHeaders.caller(signer,"POST",uri,AuthorizationContext.requireCurrent()).forEach(h::set)).body(draft)
            .retrieve().onStatus(status->status.value()==400||status.value()==409,(request,response)->{
                String message="拜访信息校验失败，请刷新后确认";
                try{var body=new tools.jackson.databind.ObjectMapper().readTree(response.getBody());String detail=body.path("message").asText();String code=body.path("code").asText();boolean publicError=response.getStatusCode().value()==400?"VALIDATION_FAILED".equals(code):"CONFLICT".equals(code);if(publicError&&!detail.isBlank()&&detail.length()<=200&&!detail.contains("\n"))message=detail;}catch(RuntimeException ignored){}
                if(response.getStatusCode().value()==400)throw new com.rigour.shared.core.exception.RequestValidationException(message);
                throw new StateConflictException(message);
            }).body(new ParameterizedTypeReference<ApiResponse<com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted>>(){});
        if(r==null||!"OK".equals(r.code())||r.data()==null)throw new StateConflictException("拜访信息校验未完成，请重试");return r.data();
    }
    public Visit checkIn(String store,CheckIn c){return post(store+"/visits",c);}
    public Visit cancel(String store,String visit,CancelVisit c){return post(store+"/visits/"+visit+"/cancel",c);}
    private Visit post(String path,Object command){var uri=URI.create(base+"/api/v1/crm/stores/"+path);var r=client.post().uri(uri).headers(h->OutboundContextHeaders.caller(signer,"POST",uri,AuthorizationContext.requireCurrent()).forEach(h::set)).body(command).retrieve().body(new ParameterizedTypeReference<ApiResponse<Visit>>(){});if(r==null||!"OK".equals(r.code())||r.data()==null)throw new StateConflictException("CRM拜访受理未确认，请重试原请求");return r.data();}
    public Context context(String store,String visit){var uri=URI.create(base+"/api/v1/crm/stores/"+store+"/visits/"+visit+"/capture");var r=client.get().uri(uri).headers(h->OutboundContextHeaders.caller(signer,"GET",uri,AuthorizationContext.requireCurrent()).forEach(h::set)).retrieve().body(new ParameterizedTypeReference<ApiResponse<Context>>(){});if(r==null||!"OK".equals(r.code())||r.data()==null)throw new StateConflictException("CRM拜访上下文不可用");return r.data();}
    public void requireStoreHistory(long store,String view) {
        var uri=org.springframework.web.util.UriComponentsBuilder.fromUriString(base)
                .pathSegment("api","v1","crm","stores",Long.toString(store),"ownerships")
                .queryParam("view",view).build().encode().toUri();
        var caller=AuthorizationContext.requireCurrent();
        var r=client.get().uri(uri).headers(h->OutboundContextHeaders.caller(signer,"GET",uri,caller).forEach(h::set))
                .retrieve().body(new ParameterizedTypeReference<ApiResponse<java.util.List<com.rigour.merchant.api.v1.model.StoreModels.Ownership>>>(){});
        if(r==null || !"OK".equals(r.code()) || r.data()==null)
            throw new AuthorizationDeniedException("crm:store:history-read");
    }

    public String evidenceAccess(String store,String visit){var uri=URI.create(base+"/api/v1/crm/stores/"+store+"/visits/"+visit+"/evidence-access");var r=client.get().uri(uri).headers(h->OutboundContextHeaders.caller(signer,"GET",uri,AuthorizationContext.requireCurrent()).forEach(h::set)).retrieve().body(new ParameterizedTypeReference<ApiResponse<String>>(){});if(r==null||!"OK".equals(r.code())||r.data()==null)throw new AuthorizationDeniedException("crm:store:history-read");return r.data();}

}
