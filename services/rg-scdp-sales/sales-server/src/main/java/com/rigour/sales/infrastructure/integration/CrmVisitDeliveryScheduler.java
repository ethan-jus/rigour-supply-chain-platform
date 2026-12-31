package com.rigour.sales.infrastructure.integration;

import com.rigour.sales.application.port.out.CrmVisitEvidenceOutbox;
import com.rigour.sales.infrastructure.persistence.SalesUuidCodec;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ApiResponse;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="rigour.sales.crm-delivery.enabled",havingValue="true")
public class CrmVisitDeliveryScheduler {
    private static final Logger LOG=LoggerFactory.getLogger(CrmVisitDeliveryScheduler.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CrmVisitEvidenceOutbox outbox;
    private final RestClient client;
    private final TrustedContextSigner signer;
    private final URI uri;
    private final Clock clock;
    private final DeliveryScope scope;

    // A limited rollout must constrain both the checkpoint scan and already queued events.
    // The default retains normal delivery. An explicit invalid value must never enable all tenants.
    private record DeliveryScope(UUID tenant,UUID profile) {
        static DeliveryScope parse(String value){
            if("ALL".equals(value))return new DeliveryScope(null,null);
            var pair=value==null?new String[0]:value.split(":",-1);
            if(pair.length!=2 || !canonical(pair[0]) || !canonical(pair[1]))
                throw new IllegalArgumentException("CRM 拜访投递范围应为 ALL 或租户 UUID:销售档案 UUID");
            return new DeliveryScope(UUID.fromString(pair[0]),UUID.fromString(pair[1]));
        }
        private static boolean canonical(String value){
            return value.matches("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
        }
        Object[] parameters(Timestamp before){
            return tenant==null?new Object[]{before}:
                    new Object[]{before,SalesUuidCodec.encode(tenant),SalesUuidCodec.encode(profile)};
        }
    }
    public CrmVisitDeliveryScheduler(JdbcTemplate jdbc,org.springframework.transaction.PlatformTransactionManager manager,
            CrmVisitEvidenceOutbox outbox,RestClient.Builder builder,TrustedContextSigner signer,Clock clock,
            String base) {
        this(jdbc,manager,outbox,builder,signer,clock,base,"ALL");
    }
    @Autowired
    public CrmVisitDeliveryScheduler(JdbcTemplate jdbc,org.springframework.transaction.PlatformTransactionManager manager,
            CrmVisitEvidenceOutbox outbox,RestClient.Builder builder,TrustedContextSigner signer,Clock clock,
            @Value("${rigour.crm.base-url:http://rigour-merchant-crm-service}") String base,
            @Value("${rigour.sales.crm-delivery.scope:ALL}") String deliveryScope) {
        scope=DeliveryScope.parse(deliveryScope);
        this.jdbc=jdbc; this.tx=new TransactionTemplate(manager); this.outbox=outbox; this.signer=signer; this.clock=clock;
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3)); factory.setReadTimeout(Duration.ofSeconds(8));
        client=builder.requestFactory(factory).build(); uri=URI.create(base.replaceAll("/+$","")+"/internal/v1/crm/store-facts/visits");
    }
    @Scheduled(fixedDelayString="${rigour.sales.crm-delivery.delay:5000}",initialDelayString="15000")
    public void tick() {
        // Closed interruptions never receive a visit result. Publish their final evidence once,
        // then let the outbox retry if needed instead of creating a new revision every 30 seconds.
        String captureScope=scope.tenant()==null?"":"AND v.tenant_id=? AND v.sales_profile_id=?";
        var captures=jdbc.queryForList("""
                SELECT v.tenant_id,v.id FROM sales_visit v WHERE v.crm_visit_id IS NOT NULL
                AND v.status<>'CANCELLED' AND NOT (v.final_reason_code <=> 'TEMPORARY_H5')
                AND (v.crm_last_enqueued_at IS NULL OR ((v.checked_out_at IS NULL OR (v.result_submitted_at IS NULL
                AND NOT (v.final_reason_code <=> 'WORK_DAY_CUTOFF') AND NOT (v.final_reason_code <=> 'PERMISSION_LOST')))
                AND v.crm_last_enqueued_at<?))
                AND NOT EXISTS(SELECT 1 FROM sales_outbox_event e WHERE e.tenant_id=v.tenant_id AND e.aggregate_id=v.id
                    AND e.event_type='CrmVisitEvidenceChanged' AND e.publish_status='PENDING')
                %s ORDER BY v.crm_last_enqueued_at,v.id LIMIT 50
                """.formatted(captureScope),scope.parameters(Timestamp.from(clock.instant().minusSeconds(30))));
        for(var capture:captures) {
            try { outbox.enqueue(SalesUuidCodec.decode((byte[])capture.get("tenant_id")),SalesUuidCodec.decode((byte[])capture.get("id"))); }
            catch(RuntimeException e) { LOG.warn("CRM evidence enqueue failed cause={}",e.getClass().getSimpleName()); }
        }
        var messages=tx.execute(status->{
            String eventScope=scope.tenant()==null?"":"""
                    AND e.tenant_id=? AND e.aggregate_type='CRM_VISIT_CAPTURE'
                    AND EXISTS(SELECT 1 FROM sales_visit v WHERE v.tenant_id=e.tenant_id
                        AND v.id=e.aggregate_id AND v.sales_profile_id=?)
                    """;
            var rows=jdbc.queryForList("""
                    SELECT e.id,e.tenant_id,e.payload_json,e.retry_count FROM sales_outbox_event e
                    WHERE e.event_type='CrmVisitEvidenceChanged' AND e.publish_status='PENDING'
                    AND (e.next_retry_at IS NULL OR e.next_retry_at<=?)
                    %s ORDER BY e.occurred_at,e.id LIMIT 20 FOR UPDATE SKIP LOCKED
                    """.formatted(eventScope),scope.parameters(Timestamp.from(clock.instant())));
            for(var row:rows) jdbc.update("UPDATE sales_outbox_event SET next_retry_at=? WHERE id=?",
                    Timestamp.from(clock.instant().plusSeconds(240)),row.get("id"));
            return rows;
        });
        for(var message:Objects.requireNonNull(messages)) {
            try {
                String tenant=SalesUuidCodec.decode((byte[])message.get("tenant_id")).toString();
                var result=client.post().uri(uri).headers(h->OutboundContextHeaders.service(signer,"POST",uri,
                        "rigour-sales-work-service",tenant,"crm:store:visit-source-write").forEach(h::set))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(message.get("payload_json").toString())
                        .retrieve().body(new ParameterizedTypeReference<ApiResponse<Void>>(){});
                if(result==null || !"OK".equals(result.code())) throw new IllegalStateException("CRM receipt missing");
                jdbc.update("UPDATE sales_outbox_event SET publish_status='PUBLISHED',published_at=?,next_retry_at=NULL WHERE id=? AND publish_status='PENDING'",
                        Timestamp.from(clock.instant()),message.get("id"));
            } catch(RuntimeException e) {
                int attempts=((Number)message.get("retry_count")).intValue();
                jdbc.update("UPDATE sales_outbox_event SET retry_count=retry_count+1,next_retry_at=? WHERE id=? AND publish_status='PENDING'",
                        Timestamp.from(clock.instant().plusSeconds(Math.min(300,5L<<Math.min(attempts,6)))),message.get("id"));
                LOG.warn("CRM evidence delivery pending cause={}",e.getClass().getSimpleName());
            }
        }
    }
}
