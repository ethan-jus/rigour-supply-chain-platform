package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import com.rigour.shared.context.ContextTrustProperties;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 授权搜索结果的短期回执。仅签服务端取得的原始候选，跨实例可验，无需缓存第三方门店清单。 */
@Component
public final class StoreCandidateTickets {
    private static final String PURPOSE = "rigour.crm.store-candidate.v1";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private final ObjectMapper json;
    private final Clock clock;
    private final SecretKeySpec key;

    public StoreCandidateTickets(ObjectMapper json, Clock clock, ContextTrustProperties trust) {
        this.json = json;
        this.clock = clock;
        // 从服务间已部署的信任材料派生本用途的独立密钥，原始密钥不签业务内容。
        this.key = deriveKey(trust);
    }

    private static SecretKeySpec deriveKey(ContextTrustProperties trust) {
        String encoded = trust.getKeysBase64().get(trust.getActiveKeyId());
        if (encoded == null || encoded.isBlank()) return null;
        byte[] master;
        try { master = Base64.getDecoder().decode(encoded.strip()); }
        catch (IllegalArgumentException malformed) { return null; }
        try {
            if (master.length < 32) return null;
            return new SecretKeySpec(mac(new SecretKeySpec(master, "HmacSHA256"),
                    PURPOSE.getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
        } finally {
            Arrays.fill(master, (byte) 0);
        }
    }

    record Payload(Poi poi, long expiresAt) {}
    Poi issue(StoreScope scope, Poi poi) {
        var data = new Payload(poi, clock.instant().plus(Duration.ofMinutes(15)).getEpochSecond());
        String payload = ENCODER.encodeToString(json.writeValueAsBytes(data));
        String ticket = payload + "." + ENCODER.encodeToString(signature(scope, payload));
        return new Poi(poi.id(),poi.name(),poi.address(),poi.publicPhone(),poi.typeCode(),
                poi.areaCode(),poi.longitude(),poi.latitude(),poi.provider(),ticket);
    }

    Payload verify(StoreScope scope, String ticket) {
        if (ticket == null || ticket.length() > 12288) throw invalid();
        int dot = ticket.indexOf('.');
        if (dot < 1 || ticket.length()-dot != 44) throw invalid();
        String payload = ticket.substring(0,dot);
        byte[] expected = ENCODER.encode(signature(scope,payload));
        if (!MessageDigest.isEqual(expected, ticket.substring(dot+1).getBytes(StandardCharsets.US_ASCII))) throw invalid();
        try {
            return json.readValue(Base64.getUrlDecoder().decode(payload), Payload.class);
        } catch (RuntimeException malformed) {
            throw invalid();
        }
    }

    void requireFresh(Payload payload) {
        if (payload.expiresAt() <= clock.instant().getEpochSecond()) throw invalid();
    }

    private byte[] signature(StoreScope scope, String payload) {
        if (key == null) {
            org.slf4j.LoggerFactory.getLogger(StoreCandidateTickets.class).error(
                    "门店地图候选回执不可用 reason=STORE_MAP_SIGNING_CONFIGURATION requestId={}",
                    com.rigour.shared.context.RequestContext.getRequestId());
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "无法确认地图结果，可手动新增", List.of());
        }
        return mac(key,json.writeValueAsBytes(List.of(PURPOSE,scope.access().tenantId(),scope.access().userId(),
                scope.catalog().version(),payload)));
    }
    private static byte[] mac(SecretKeySpec key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("门店候选签名不可用",error);
        }
    }
    private static RequestValidationException invalid() {
        return new RequestValidationException("地图结果已失效，请重新搜索后再加入公海");
    }
}
