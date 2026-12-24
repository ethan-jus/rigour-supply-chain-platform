package com.rigour.integration.infrastructure.domain;

import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.SceneStore.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.hash;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class WecomSceneProvider implements Provider {
    private final HttpWecomSources sources;
    public WecomSceneProvider(HttpWecomSources sources){this.sources=sources;}
    public Receipt create(Owner o,String state){
        // The 10-minute display window is local. A temporary chat is not a customer relationship.
        var result=sources.official(o.domain()).contactWay("add_contact_way",Map.of(
                "type",1,"scene",2,"user",List.of(o.user()),"state",state,"skip_verify",false,"is_temp",false));
        var id=result.path("config_id").asString("");
        if(result.path("errcode").asInt(-1)!=0 || id.isBlank() || id.length()>256)return null;
        String url=result.path("qr_code").asString("");
        return new Receipt(id,allowed(url)?url:"",hash(state),hash(o.user()));
    }
    static boolean allowed(String raw){
        try{
            URI uri=URI.create(raw);
            return raw.length()<=2048 && "https".equals(uri.getScheme()) && uri.getHost()!=null &&
                    Set.of("wework.qpic.cn","work.weixin.qq.com").contains(uri.getHost()) &&
                    uri.getRawUserInfo()==null && uri.getPort()==-1 && uri.getRawFragment()==null;
        }catch(RuntimeException invalid){return false;}
    }
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    public String image(Receipt r){
        if(!allowed(r.url()))return null;
        try{
            var req=HttpRequest.newBuilder(URI.create(r.url())).timeout(Duration.ofSeconds(4)).GET().build();
            var res=HTTP.send(req,HttpResponse.BodyHandlers.ofInputStream());
            try(var in=res.body()){
                var mime=res.headers().firstValue("Content-Type").orElse("").split(";")[0].trim();
                if(res.statusCode()!=200 || !Set.of("image/png","image/jpeg").contains(mime))return null;
                byte[] bytes=in.readNBytes(262145);
                if(bytes.length<16 || bytes.length>262144)return null;
                var header=HexFormat.of().formatHex(bytes,0,8);
                if(mime.equals("image/png")?!header.equals("89504e470d0a1a0a"):!header.startsWith("ffd8ff"))return null;
                return "data:"+mime+";base64,"+Base64.getEncoder().encodeToString(bytes);
            }
        }catch(InterruptedException ex){Thread.currentThread().interrupt();return null;}
        catch(Exception ex){return null;}
    }
    public boolean remove(Domain d,Receipt receipt){
        var official=sources.official(d);
        var body=Map.of("config_id",receipt.id());
        var response=official.contactWay("get_contact_way",body);
        var actual=response.path("contact_way");
        var users=actual.path("user");
        if(response.path("errcode").asInt(-1)!=0 || !receipt.id().equals(actual.path("config_id").asString(""))
                || actual.path("type").asInt(-1)!=1 || actual.path("scene").asInt(-1)!=2
                || !receipt.stateHash().equals(hash(actual.path("state").asString("")))
                || !users.isArray() || users.size()!=1 || !receipt.userHash().equals(hash(users.get(0).asString(""))))
            return false;
        return official.contactWay("del_contact_way",body).path("errcode").asInt(-1)==0;
    }
}
