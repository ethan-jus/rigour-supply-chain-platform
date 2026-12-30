package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.ContextTrustProperties;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StoreCandidateTicketsTest {
    private final StoreReferenceClient refs=mock(StoreReferenceClient.class);
    private final StorePoolStore db=mock(StorePoolStore.class);
    private final StorePoiClient maps=mock(StorePoiClient.class);
    private final Poi poi=new Poi("test_1","新星台球","会展路16号",null,null,"110101",new BigDecimal("116.41"),new BigDecimal("39.96"),"TIANDITU");
    private final String id=UUID.randomUUID().toString();

    private StoreCandidateTickets tickets(long seconds) {
        var trust=new ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        return new StoreCandidateTickets(new ObjectMapper(),Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC),trust);
    }
    private StoreScope access(String tenant,String user,String version,String area) {
        var grant=new StoreAccessView.Grant("SELF",List.of(),false,false,List.of(new StoreAccessView.Area(version,area)));
        var access=new StoreAccessView(tenant,user,"crm:lead:create",1,"e","E","销售","d",Set.of("crm:lead:create"),List.of(grant),false,List.of());
        var catalog=new AdminDivisionCatalog(version,"test","test",List.of(new AdminDivisionCatalog.Node("110101","东城区","COUNTY",null,"NORTH")));
        when(refs.access("crm:lead:create")).thenReturn(access);
        when(refs.divisions()).thenReturn(catalog);
        return new StoreScope(access,catalog,Map.of());
    }
    @Test void invalidConfigurationNeverIssuesOrAcceptsTicketsOrBlocksOtherCapabilities() {
        var scope=access("t","u","1","110101");
        var disabled=new StoreCandidateTickets(new ObjectMapper(),Clock.systemUTC(),new ContextTrustProperties());
        var valid=tickets(0).issue(scope,poi).ticket();
        assertThatThrownBy(()->disabled.issue(scope,poi)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThatThrownBy(()->disabled.verify(scope,valid)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
    }
    @Test void bindingExpiryAndReplayAcrossInstances() {
        var scope=access("t","u","1","110101");
        var receipt=tickets(0).issue(scope,poi).ticket();
        var other=tickets(899);
        var parsed=other.verify(scope,receipt);
        assertThat(parsed.poi()).isEqualTo(poi);
        other.requireFresh(parsed);
        assertThatThrownBy(()->tickets(900).requireFresh(parsed)).isInstanceOf(RequestValidationException.class);
        for (var target: List.of(access("t2","u","1","110101"),access("t","u2","1","110101"),access("t","u","2","110101")))
            assertThatThrownBy(()->other.verify(target,receipt)).isInstanceOf(RequestValidationException.class);
        for (var bad:List.of("bad",receipt+"a", "X"+receipt.substring(1), "x".repeat(13000)))
            assertThatThrownBy(()->other.verify(scope,bad)).isInstanceOf(RequestValidationException.class);
        access("t","u","1","110101");
        var svc=new StorePoolService(refs,null,db,maps,null,null,tickets(901));
        var command=new MapAdmission(id,receipt);
        assertThatThrownBy(()->svc.admitMap(command)).isInstanceOf(RequestValidationException.class);
        when(db.findAdmittedByRequest(any(),any())).thenReturn(Optional.of(new Admission("9",poi.name())));
        assertThat(svc.admitMap(command).storeId()).isEqualTo("9");
        access("t","u","1","110102");
        assertThatThrownBy(()->svc.admitMap(command)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(maps);
        verify(db,never()).admitCandidate(any(),any(),any(),any());
    }
    @Test void noTicketForHeldStoreOrUnrelatedResultsAndNoIdSpoofingOnLegacyEndpoint() {
        access("t","u","1","110101");
        var svc=new StorePoolService(refs,null,db,maps,null,null,tickets(0));
        when(maps.discover("t","新星台球","110101",null,null,null)).thenReturn(List.of(poi,
                new Poi("other","某超市","无关地址",null,null,"110101",poi.longitude(),poi.latitude(),"TIANDITU")));
        when(db.intakeCandidates(any(),eq(List.of(poi)))).thenReturn(List.of(new IntakeCandidate(poi,"HELD",null,null)));
        var rows=svc.discover(new IntakeQuery("新星台球","110101",null,null,null,null),true,true).items();
        assertThat(rows).singleElement().satisfies(hit->assertThat(hit.poi().ticket()).isNull());
        assertThatThrownBy(()->svc.admit(new AmapAdmission(id,"A1","TIANDITU"))).isInstanceOf(RequestValidationException.class);
        verify(maps,never()).detail(anyString(),anyString());
    }
}
