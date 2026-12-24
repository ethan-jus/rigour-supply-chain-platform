package com.rigour.integration.api.controller;

import com.rigour.integration.application.service.wecom.*;
import com.rigour.shared.context.AuthorizationContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class WecomCallbackController {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WecomCallbackController.class);
    private final ScopeConfig scopes;
    private final EventConfig config;
    private final EventStore store;
    private final WecomCallback callback;
    public WecomCallbackController(ScopeConfig scopes,EventConfig config,EventStore store,WecomCallback callback){
        this.scopes=scopes;this.config=config;this.store=store;this.callback=callback;
    }
    @PostMapping(value="/internal/v1/integration/wecom/callback",produces=MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> receive(@RequestBody WecomCallback.Input input){
        var actor=AuthorizationContext.requireCurrent();
        if(!config.isEnabled() || !"SERVICE".equals(actor.principalScope()) ||
                !actor.principalId().equals(UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(StandardCharsets.UTF_8))) ||
                !actor.permissions().contains("integration:wecom:callback"))return ResponseEntity.notFound().build();
        long left=input.deadline()-System.currentTimeMillis();
        if(left<=0 || left>3000)return ResponseEntity.status(503).build();
        try{
            var route=config.getRoutes().stream().filter(r->r.ref().equals(input.route())).findFirst().orElseThrow();
            var domains=scopes.getDomains().stream().filter(route::owns).toList();
            if(domains.isEmpty())return ResponseEntity.notFound().build();
            var verified=callback.verify(route,input,Instant.now());
            if(!input.verification())store.receive(route,domains,verified.event(),input.deadline());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(input.verification()?verified.echo():"success");
        }catch(Exception rejected){
            LOG.warn("企微回调未确认，分类 {}",rejected instanceof ScopeModels.Failure?"VALIDATION_OR_KEY":"UNAVAILABLE");
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).build();
        }
    }
}
