package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.ContextTrustProperties;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import com.rigour.merchant.api.StorePoolController;
import com.rigour.merchant.api.StoreLeadPhotoController;
import com.rigour.shared.core.api.ApiErrorDetail;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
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

    private static final String BASE="/api/v1/crm/stores/intake";
    private static final IntakeQuery QUERY=new IntakeQuery("新星台球","110101",null,null,null,null);

    @Test void releasedAppsRoundTripOpaquePoiIdThroughTheOldRoutesWithoutLosingOrigin() throws Exception {
        access("t","u","1","110101");
        var service=new StorePoolService(refs,null,db,maps,null,null,tickets(0));
        var controller=new StorePoolController(service);
        var mvc=MockMvcBuilders.standaloneSetup(controller).build();
        var json=new ObjectMapper();
        when(maps.discover("t","新星台球","110101",null,null,null)).thenReturn(List.of(poi));
        when(db.intakeCandidates(any(),eq(List.of(poi)))).thenReturn(List.of(new IntakeCandidate(poi,"NEW",null,null)));
        when(db.admitCandidate(any(),eq(new AmapAdmission(id,poi.id(),"TIANDITU")),eq(poi),isNull()))
                .thenReturn(new Admission("42",poi.name()));
        var response=mvc.perform(get(BASE+"/discover").param("ownership","true")
                .param("keyword",QUERY.keyword()).param("areaCode",QUERY.areaCode()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var data=json.readTree(response.getContentAsByteArray()).get("data");
        var candidate=data.get("items").get(0);
        assertThat(data.get("coordinateSystem").asText()).isEqualTo("GCJ02");
        assertThat(candidate.get("state").asText()).isEqualTo("NEW");
        var wirePoi=candidate.get("poi");
        assertThat(wirePoi.get("provider").asText()).isEqualTo("TIANDITU");
        assertThat(wirePoi.hasNonNull("ticket")).isFalse();
        var opaque=wirePoi.get("id").asText();
        assertThat(opaque).isNotEqualTo(poi.id()).startsWith("map:v1:");
        var admission=mvc.perform(post(BASE+"/amap").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("requestId",id,"poiId",opaque))))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(admission.getContentAsByteArray()).at("/data/storeId").asText()).isEqualTo("42");
        verify(maps).discover("t","新星台球","110101",null,null,null);
        verifyNoMoreInteractions(maps);
        assertThatThrownBy(()->controller.admit(new AmapAdmission(id,opaque+"x")))
                .isInstanceOf(RequestValidationException.class);
        access("t","different-user","1","110101");
        assertThatThrownBy(()->controller.admit(new AmapAdmission(id,opaque)))
                .isInstanceOf(RequestValidationException.class);
        access("t","u","1","110102");
        assertThatThrownBy(()->controller.admit(new AmapAdmission(id,opaque)))
                .isInstanceOf(AuthorizationDeniedException.class);
        verify(db,times(1)).admitCandidate(any(),any(),any(),any());
    }

    @Test void legacyReviewCannotBecomeAnAdmissionOrAnAmapLead() throws Exception {
        access("t","u","1","110101");
        var controller=new StorePoolController(new StorePoolService(refs,null,db,maps,null,null,tickets(0)));
        when(maps.discover("t","新星台球","110101",null,null,null)).thenReturn(List.of(poi));
        when(db.intakeCandidates(any(),eq(List.of(poi)))).thenReturn(List.of(new IntakeCandidate(poi,"REVIEW",null,null)));
        var item=controller.discover(QUERY,true,null).getBody().data().items().get(0);
        assertThat(item.state()).isEqualTo("REVIEW");
        assertThatThrownBy(()->controller.admit(new AmapAdmission(id,item.poi().id())))
                .isInstanceOf(RequestValidationException.class);
        verify(db,never()).admitCandidate(any(),any(),any(),any());
        var svc=mock(StorePoolService.class);
        var photo=new StoreLeadPhotoController(svc,new ObjectMapper());
        var file=new MockMultipartFile("file",new byte[]{1,2,3});
        var legacy=new LeadCommand(id,poi.name(),"改过的地址","110101",poi.longitude(),poi.latitude(),
                null,"POI_080113","GCJ02",item.poi().id());
        var manual=new LeadCommand(id,poi.name(),"改过的地址","110101",poi.longitude(),poi.latitude(),
                null,"POI_080113","GCJ02");
        var json=new ObjectMapper();
        photo.submit(json.writeValueAsString(legacy),file);
        verify(svc).submit(eq(manual),any(byte[].class));
        photo.resubmit("12",json.writeValueAsString(new Resubmit(7,legacy)),file);
        verify(svc).resubmit(eq("12"),eq(new Resubmit(7,manual)),any(byte[].class));
        photo.resubmitWithoutPhoto("12",new Resubmit(7,legacy));
        verify(svc).resubmitWithoutPhoto("12",new Resubmit(7,manual));
        var ctrl=new StorePoolController(svc);
        ctrl.submit(legacy);
        verify(svc).submit(manual);
        ctrl.resubmit("12",new Resubmit(7,legacy));
        verify(svc).resubmit("12",new Resubmit(7,manual));
    }

    @Test void legacyManualEntryOnlyDegradesExplicitMapOutages() {
        var svc=mock(StorePoolService.class);
        var ctrl=new StorePoolController(svc);
        var failure=new BusinessException(ErrorCode.SERVICE_UNAVAILABLE,"暂不可用",List.of(
                new ApiErrorDetail("amap","AMAP_DAILY_LIMIT","限额"),
                new ApiErrorDetail("tianditu","TIANDITU_LIMIT","限额")));
        var other=new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        when(svc.discover(QUERY,true,true)).thenThrow(failure,failure,other);
        var response=ctrl.discover(QUERY,true,null);
        assertThat(response.getHeaders().getFirst("X-Store-Map-Status")).isEqualTo("unavailable");
        assertThat(response.getBody().data().items()).isEmpty();
        assertThat(response.getBody().data().coordinateSystem()).isEqualTo("GCJ02");
        assertThatThrownBy(()->ctrl.discover(QUERY,true,true)).isSameAs(failure);
        assertThatThrownBy(()->ctrl.discover(QUERY,true,null)).isSameAs(other);
    }

    @Test void backupAwareAndExplicitOptOutKeepTheirContractsAndOldLocationEnablesFallback() throws Exception {
        var svc=mock(StorePoolService.class);
        var ctrl=new StorePoolController(svc);
        var signed=tickets(0).issue(access("t","u","1","110101"),poi);
        var result=new IntakeResult(List.of(new IntakeCandidate(signed,"NEW",null,null)),"GCJ02");
        when(svc.discover(QUERY,true,true)).thenReturn(result);
        assertThat(ctrl.discover(QUERY,true,true).getBody().data()).isSameAs(result);
        ctrl.discover(QUERY,true,false);
        verify(svc).discover(QUERY,true,false);
        ctrl.discover(QUERY,false,null);
        verify(svc).discover(QUERY,false,false);
        var command=new AmapAdmission(id,"B0001");
        ctrl.admit(command);
        verify(svc).admit(command);
        verify(svc,never()).admitMap(any());
        var mvc=MockMvcBuilders.standaloneSetup(ctrl).build();
        mvc.perform(get(BASE+"/location").param("longitude","116.4")
                .param("latitude","39.9").param("coordinateSystem","WGS84")).andExpect(status().isOk());
        verify(svc).intakeLocation(116.4,39.9,"WGS84",true);
    }
}
