package com.rigour.gateway.security;

import com.rigour.shared.context.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.filter.OncePerRequestFilter;

/** One exact public endpoint. Forward a newly constructed service request, never the caller's headers. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE+1)
@ConditionalOnProperty(name="rigour.wecom.callbacks.enabled",havingValue="true")
public class WecomCallbackFilter extends OncePerRequestFilter {
    private static final String PREFIX="/callbacks/wecom/v1/";
    private final RestClient client;
    private final URI endpoint;
    private final TrustedContextSigner signer;
    private final Semaphore slots=new Semaphore(64);
    private final Map<String,Integer> counts=new HashMap<>();
    private long second;
    public WecomCallbackFilter(RestClient.Builder builder,TrustedContextSigner signer,
            @Value("${rigour.integration.base-url:http://rigour-integration-migration-service}") String base) {
        this.signer=signer;
        endpoint=URI.create(base+"/internal/v1/integration/wecom/callback");
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(450));
        factory.setReadTimeout(Duration.ofMillis(2400));
        client=builder.clone().requestFactory(factory).build();
    }
    private synchronized boolean accept(String source){
        long now=System.currentTimeMillis()/1000;
        if(second!=now){second=now;counts.clear();}
        return (counts.size()<4096 || counts.containsKey(source)) && counts.merge(source,1,Integer::sum)<=60;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request){
        return !request.getRequestURI().startsWith(PREFIX);
    }
    @Override protected void doFilterInternal(HttpServletRequest r,HttpServletResponse res,FilterChain unused) throws IOException {
        long deadline=System.currentTimeMillis()+2950;
        res.setHeader("Cache-Control","no-store");
        String route=r.getRequestURI().substring(PREFIX.length());
        boolean get="GET".equals(r.getMethod());
        if(!route.matches("[A-Za-z0-9_-]{32,96}") || !(get || "POST".equals(r.getMethod()))){
            res.setStatus(404);return;
        }
        if(!accept(r.getRemoteAddr()) || !slots.tryAcquire()){res.setStatus(429);return;}
        try {
            if(r.getContentLengthLong()>65536 || r.getQueryString()==null || r.getQueryString().length()>8192
                    || r.getHeader("Content-Encoding")!=null){res.setStatus(400);return;}
            var bytes=r.getInputStream().readNBytes(65537);
            if(bytes.length>65536 || get!=(bytes.length==0)){res.setStatus(400);return;}
            var query=new HashMap<String,String>();
            for(String part:r.getQueryString().split("&",-1)){
                int i=part.indexOf('=');
                if(i<1)throw new IllegalArgumentException();
                String key=part.substring(0,i);
                String value=java.net.URLDecoder.decode(part.substring(i+1),StandardCharsets.UTF_8);
                if(value.isEmpty() || query.put(key,value)!=null)throw new IllegalArgumentException();
            }
            var keys=new HashSet<>(Set.of("msg_signature","timestamp","nonce"));
            if(get) keys.add("echostr");
            if(!keys.equals(query.keySet()))throw new IllegalArgumentException();
            var body=Map.of("route",route,"verification",get,"query",query,"xml",new String(bytes,StandardCharsets.UTF_8),"deadline",deadline);
            var actor=new CallerIdentity("SERVICE",UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(StandardCharsets.UTF_8)),
                    null,null,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of("integration:wecom:callback"));
            var job=new FutureTask<>(()->client.post().uri(endpoint).headers(h->OutboundContextHeaders.caller(signer,"POST",endpoint,actor)
                    .forEach(h::set)).body(body).retrieve().body(String.class));
            long left=deadline-System.currentTimeMillis();
            if(left<=0){res.setStatus(503);return;}
            Thread.startVirtualThread(job);
            String result;
            try { result=job.get(left,TimeUnit.MILLISECONDS); }
            finally { job.cancel(true); }
            if(result==null || (!get && !"success".equals(result)))throw new IllegalStateException();
            res.setContentType("text/plain;charset=UTF-8");
            res.getWriter().write(result);
        } catch(IllegalArgumentException invalid){res.setStatus(400);}
        catch(InterruptedException e){Thread.currentThread().interrupt();res.setStatus(503);}
        catch(Exception unavailable){res.setStatus(503);}
        finally {slots.release();}
    }
}
