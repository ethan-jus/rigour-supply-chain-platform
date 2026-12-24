package com.rigour.integration.application.service.wecom;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConfigurationProperties("rigour.wecom")
public class ScopeConfig {
    private List<Domain> domains=List.of();
    private boolean checksEnabled, bindingsEnabled, downstreamEnabled;
    public List<Domain> getDomains(){ return domains; }
    public void setDomains(List<Domain> value){
        Set<String> seen=new HashSet<>();
        Map<List<String>,String> byApp=new HashMap<>(), byIdentity=new HashMap<>();
        for (var d:value) {
            var app=List.of(d.tenant(),d.corpId(),d.agentId());
            var identity=List.of(d.tenant(),d.identityScope());
            var prior=byApp.put(app,d.identityScope());
            var owner=byIdentity.put(identity,hash(app));
            if (!seen.add(d.tenantId()+"/"+d.scopeId()) || prior!=null && !prior.equals(d.identityScope())
                    || owner!=null && !owner.equals(hash(app))) throw new IllegalArgumentException("企微授权域重复或身份不一致");
        }
        domains=List.copyOf(value);
    }
    public void setChecksEnabled(boolean value){ checksEnabled=value; }
    public void setBindingsEnabled(boolean value){ bindingsEnabled=value; }
    public void setDownstreamEnabled(boolean value){ downstreamEnabled=value; }
    public boolean isChecksEnabled(){ return checksEnabled; }
    public boolean isBindingsEnabled(){ return bindingsEnabled; }
    public boolean isDownstreamEnabled(){ return downstreamEnabled; }

    public record Domain(UUID tenantId,String scopeId,String label,String corpId,String agentId,String departmentId,
                         String partyId,String credentialRef,boolean callbackReady,String legacyIdentityScope) {
        public Domain {
            if (tenantId==null || !identifier(scopeId) || scopeId.length()>64 || !identifier(label)
                    || !identifier(corpId) || !number(agentId) || !number(departmentId) || !number(partyId)
                    || credentialRef!=null && !credentialRef.matches("[A-Z0-9_]{1,32}")
                    || legacyIdentityScope!=null && !identifier(legacyIdentityScope))
                throw new IllegalArgumentException("企微授权域配置无效");
        }
        public String identityScope(){
            return legacyIdentityScope==null ? "wecom:v1:"+hash(List.of(corpId,agentId)) : legacyIdentityScope;
        }
        public String key(){ return hash(List.of(corpId,agentId,scopeId,departmentId,partyId,identityScope(),Objects.toString(credentialRef,""))); }
        public String tenant(){return tenantId.toString();}
    }
    public static boolean identifier(String s) {
        return s!=null && !s.isBlank() && s.equals(s.strip()) && s.length()<=192 && s.chars().noneMatch(Character::isISOControl);
    }
    static boolean number(String s){return s!=null && s.matches("[1-9][0-9]{0,18}");}
    private static final ObjectMapper JSON=new ObjectMapper();
    public static String hash(Object v){
        try {
            byte[] data=JSON.writeValueAsString(v).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
