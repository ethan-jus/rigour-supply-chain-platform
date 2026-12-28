package com.rigour.integration.infrastructure.domain;

import static com.rigour.hr.api.v1.model.WecomStaff.*;
import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import com.rigour.integration.api.v1.model.WecomDelta;
import com.rigour.integration.api.v1.model.WecomDelta.Tag;
import com.rigour.integration.application.service.wecom.ScopeConfig;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeSources;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.*;

@Component
public final class HttpWecomSources implements ScopeSources {
    private final RestClient hr;
    private final String base;
    private final TrustedContextSigner signer;
    public HttpWecomSources(RestClient.Builder builder, TrustedContextSigner signer,
                            @Value("${rigour.hr.base-url:http://rigour-hr-payroll-service}") String base) {
        this.hr=builder.build(); this.signer=signer; this.base=base+PATH;
    }

    @Override public Page staff(Domain d,String after,Long version) {
        var url=UriComponentsBuilder.fromUriString(base).queryParam("departmentId",d.departmentId())
                .queryParam("after",after).queryParamIfPresent("version",Optional.ofNullable(version)).build().toUri();
        try {
            var response=hr.get().uri(url).headers(h->OutboundContextHeaders.service(signer,"GET",url,CLIENT,d.tenant(),READ)
                    .forEach(h::set)).retrieve().body(new ParameterizedTypeReference<ApiResponse<Page>>(){});
            if (response!=null && "OK".equals(response.code()) && response.data()!=null) return response.data();
        } catch (RuntimeException ignored) { /* Never include upstream response bodies. */ }
        throw new Failure("HR_UNAVAILABLE");
    }

    @Override public Numbers numbers(Domain d,Verify command) {
        var url=URI.create(base+"/verify-mobiles");
        try {
            var response=hr.post().uri(url).headers(h->OutboundContextHeaders.service(signer,"POST",url,CLIENT,d.tenant(),VERIFY)
                    .forEach(h::set)).body(command).retrieve().body(new ParameterizedTypeReference<ApiResponse<Numbers>>(){});
            if (response!=null && "OK".equals(response.code()) && response.data()!=null) return response.data();
        } catch (RuntimeException ignored) { /* no PII */ }
        throw new Failure("HR_VERIFY_UNAVAILABLE");
    }

    @Override public Directory directory(Domain d) {return official(d);}
    Official official(Domain d) {
        String prefix=d.credentialRef()==null ? "WECOM_" : "WECOM_"+d.credentialRef()+"_";
        String secret=System.getenv(prefix+"APP_SECRET");
        if (!d.corpId().equals(System.getenv(prefix+"CORP_ID")) || !d.agentId().equals(System.getenv(prefix+"AGENT_ID"))
                || secret==null || secret.isBlank()) throw new Failure("CREDENTIAL_SCOPE");
        return new Official(d,secret);
    }

    // No automatic redirects, request logging or general-purpose external URL input.
    static final class Official implements Directory {
        private static final ObjectMapper JSON=new ObjectMapper();
        private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final Domain domain;
        private final String token;
        Official(Domain domain,String secret){
            this.domain=domain;
            token=call("gettoken",Map.of("corpid",domain.corpId(),"corpsecret",secret),null).path("access_token").asString("");
            if (token.isBlank()) throw new Failure("TOKEN_UNAVAILABLE");
        }
        // Official belongs to exactly one authorized domain and one delta or employee snapshot.
        private Map<String,Tag> labels;
        Map<String,Tag> corporateTags(){
            if(labels==null){
                // Avoid repeated requests in the same snapshot if the dictionary is throttled.
                labels=Map.of();
                labels=parseTags(exchange("externalcontact/get_corp_tag_list",Map.of(),Map.of()));
            }
            return labels;
        }
        static Map<String,Tag> parseTags(JsonNode response){
            var result=new HashMap<String,Tag>();
            for(var group:response.path("tag_group")){
                if(group.path("deleted").asBoolean(false))continue;
                String title=group.path("group_name").asString("");
                for(var tag:group.path("tag")){
                    if(tag.path("deleted").asBoolean(false))continue;
                    String id=tag.path("id").asString(""),name=tag.path("name").asString("");
                    if(WecomDelta.identifier(id,192) && WecomDelta.identifier(name,256))
                        result.put(id,new Tag(id,WecomDelta.identifier(title,256)?title:null,name,1));
                }
            }
            return Map.copyOf(result);
        }
        JsonNode customer(String external,String cursor){
            var params=new HashMap<String,String>();
            params.put("external_userid",external);
            if(!cursor.isEmpty())params.put("cursor",cursor);
            return call("externalcontact/get",params,null);
        }
        private JsonNode call(String path,Map<String,String> params,String phone){
            return exchange(path,params,phone==null?null:Map.of("mobile",phone));
        }
        JsonNode contactWay(String operation,Object body){
            if(!Set.of("add_contact_way","get_contact_way","del_contact_way").contains(operation))throw new Failure("INVALID_OPERATION");
            return exchange("externalcontact/"+operation,Map.of(),body);
        }
        JsonNode customers(String user,String cursor){
            var request=new HashMap<String,Object>();
            request.put("userid_list",List.of(user));request.put("limit",100);
            if(!cursor.isEmpty())request.put("cursor",cursor);
            return exchange("externalcontact/batch/get_by_user",Map.of(),request);
        }
        private JsonNode exchange(String path,Map<String,String> params,Object body){
            var uri=UriComponentsBuilder.fromUriString("https://qyapi.weixin.qq.com/cgi-bin/"+path);
            if (token!=null) uri.queryParam("access_token",token);
            params.forEach(uri::queryParam);
            for (int attempt=0;attempt<3;attempt++) {
                try {
                    var req=HttpRequest.newBuilder(uri.build().encode().toUri()).timeout(Duration.ofSeconds(6));
                    if (body!=null) req.header("Content-Type","application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body),StandardCharsets.UTF_8));
                    var response=HTTP.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
                    if(path.startsWith("externalcontact/")){
                        if(response.statusCode()==429)throw new Failure("RATE_LIMIT");
                        if(response.statusCode()!=200)throw new Failure("WECOM_UNAVAILABLE");
                        var page=JSON.readTree(response.body());
                        if(retry(path,page))throw new Failure("RATE_LIMIT");
                        return page;
                    }
                    if (response.statusCode()==200) {
                        var json=JSON.readTree(response.body());
                        if (!retry(path,json)) return json;
                    }
                    if (attempt<2) Thread.sleep(300L << attempt);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt(); throw new Failure("INTERRUPTED");
                } catch (Failure ex) { throw ex; }
                catch (Exception ignored) { throw new Failure("WECOM_UNAVAILABLE"); }
            }
            throw new Failure("RETRY_EXHAUSTED");
        }
        static boolean retry(String path,JsonNode json) {
            var code=json.path("errcode");
            if (!code.isIntegralNumber()) throw new Failure("WECOM_REJECTED");
            return switch(code.toString()) {
                case "0" -> false;
                case "60111" -> {
                    if (!"user/getuserid".equals(path)) throw new Failure("WECOM_REJECTED");
                    yield false;
                }
                case "45009","45011" -> true;
                default -> throw new Failure("WECOM_REJECTED");
            };
        }
        private static String numberId(JsonNode node) {
            String value=node.isIntegralNumber()?node.toString():node.isString()?node.asString():"";
            if (!value.matches("0|[1-9][0-9]{0,18}")) throw new Failure("INVALID_DIRECTORY");
            return value;
        }
        private static String account(JsonNode node) {
            if (!node.isString() || !ScopeConfig.identifier(node.asString())) throw new Failure("INVALID_DIRECTORY");
            return node.asString();
        }
        private static Set<String> ids(JsonNode array,String field) {
            if (!array.isArray()) throw new Failure("INCOMPLETE_DIRECTORY");
            Set<String> values=new TreeSet<>();
            for (var item:array) {
                String id=field==null ? numberId(item) : account(field.isEmpty()?item:item.path(field));
                if (!values.add(id)) throw new Failure("INVALID_DIRECTORY");
            }
            return values;
        }
        private static void checkApp(Domain domain,JsonNode app) {
            if (!domain.agentId().equals(numberId(app.path("agentid"))) || app.path("close").asInt(-1)!=0)
                throw new Failure("APP_DISABLED");
        }
        @Override public Roster roster() {
            var app=call("agent/get",Map.of("agentid",domain.agentId()),null);
            checkApp(domain,app);
            return parseRoster(domain,app,call("department/list",Map.of(),null).path("department"),
                    call("user/simplelist",Map.of("department_id",domain.partyId(),"fetch_child","0"),null).path("userlist"),
                    call("externalcontact/get_follow_user_list",Map.of(),null).path("follow_user"));
        }
        static Roster parseRoster(Domain domain,JsonNode app,JsonNode departments,JsonNode users,JsonNode contacts) {
            checkApp(domain,app);
            if (!departments.isArray()) throw new Failure("INCOMPLETE_DIRECTORY");
            var parents=new HashMap<String,String>();
            for (var item:departments) {
                if (parents.put(numberId(item.path("id")),numberId(item.path("parentid")))!=null)
                    throw new Failure("INVALID_DIRECTORY");
            }
            var permitted=app.path("allow_partys").path("partyid");
            var allowed=permitted.isArray()?ids(permitted,null):Set.<String>of();
            var direct=app.path("allow_userinfos").path("user");
            var visible=direct.isArray()?ids(direct,"userid"):new TreeSet<String>();
            var seen=new HashSet<String>();
            boolean inherited=false;
            for (String id=domain.partyId();!"0".equals(id);id=parents.get(id)) {
                if (!parents.containsKey(id) || !seen.add(id)) throw new Failure("DEPARTMENT_UNKNOWN");
                if (allowed.contains(id)) { inherited=true; break; }
            }
            var members=ids(users,"userid");
            if (inherited) visible.addAll(members);
            visible.retainAll(members);
            var followers=ids(contacts,"");
            followers.retainAll(members);
            if (members.isEmpty() || followers.isEmpty()) throw new Failure("EMPTY_DIRECTORY");
            return new Roster(true,members,visible,followers);
        }
        @Override public String lookup(String phone) {
            return parseLookup(call("user/getuserid",Map.of(),phone));
        }
        static String parseLookup(JsonNode result) {
            return result.path("errcode").asInt(-1)==60111 ? null : account(result.path("userid"));
        }
        @Override public User user(String id) {
            return parseUser(domain,id,call("user/get",Map.of("userid",id),null));
        }
        static User parseUser(Domain domain,String id,JsonNode u) {
            if (!id.equals(account(u.path("userid")))) throw new Failure("ACCOUNT_MISMATCH");
            return new User(id,u.path("name").asString(""),u.path("status").asInt(-1)==1,
                    ids(u.path("department"),null).contains(domain.partyId()));
        }
    }
}
