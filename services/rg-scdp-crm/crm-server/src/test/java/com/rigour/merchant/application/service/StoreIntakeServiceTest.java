package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;

class StoreIntakeServiceTest {
    final StoreReferenceClient references=mock(StoreReferenceClient.class);
    final StorePoolStore store=mock(StorePoolStore.class);
    final StorePoiClient pois=mock(StorePoiClient.class);
    final StorePoolService service=new StorePoolService(references,mock(CrmEmployeeClient.class),store,pois,mock(StoreLifecycleService.class), null);
    final Poi poi=new Poi("B001","核实球馆","湖墅南路1号",null,"080113","330105",new BigDecimal("120.15"),new BigDecimal("30.28"));
    final AdminDivisionCatalog catalog=new AdminDivisionCatalog("V","test","test",List.of(
            new AdminDivisionCatalog.Node("330000","浙江省","PROVINCE",null,"EAST"),
            new AdminDivisionCatalog.Node("330100","杭州市","PREFECTURE","330000",null),
            new AdminDivisionCatalog.Node("330105","拱墅区","COUNTY","330100",null),
            new AdminDivisionCatalog.Node("330200","宁波市","PREFECTURE","330000",null),
            new AdminDivisionCatalog.Node("330203","海曙区","COUNTY","330200",null),
            new AdminDivisionCatalog.Node("620000","甘肃省","PROVINCE",null,"NORTHWEST"),
            new AdminDivisionCatalog.Node("620100","兰州市","PREFECTURE","620000",null),
            new AdminDivisionCatalog.Node("620102","城关区","COUNTY","620100",null)));
    StoreAccessView access(String action,String employee) {
        return new StoreAccessView("T","U",action,1,employee,employee==null?null:"E1","操作人","10",Set.of(action),
                List.of(new StoreAccessView.Grant("ALL",List.of(),false,false,List.of(new StoreAccessView.Area("V","330100")))),false,List.of());
    }
    @BeforeEach void setup() {
        when(references.access("crm:lead:create")).thenReturn(access("crm:lead:create",null));
        when(references.divisions()).thenReturn(catalog);
        when(references.storeTypeCodes("T")).thenReturn(Set.of("POI_080113"));
        when(references.businessStatusCodes("T")).thenReturn(Set.of("UNKNOWN","OPEN","TEMP_CLOSED","CLOSED"));
    }
    LeadCommand manual(String area,String type,String coordinateSystem) {
        return new LeadCommand(UUID.randomUUID().toString(),"手动球馆","实地核实地址",area,poi.longitude(),poi.latitude(),null,type,coordinateSystem);
    }
    @Test void ordinaryMaintenanceCannotDeleteOrRestoreStores() {
        when(references.access("crm:store:manage")).thenReturn(access("crm:store:manage",null));
        var cmd=new Correction(UUID.randomUUID().toString(),1,"核实为误建门店");
        assertThatThrownBy(()->service.archive("123",false,cmd)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.archive("123",true,cmd)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
    @Test void adminWithoutEmployeeCanCreateButCannotClaim() {
        var c=manual("330105","POI_080113","WGS84");
        service.submit(c);
        verify(store).submit(any(),eq(c),isNull(),eq(StorefrontRecognition.Result.missingPhoto()),argThat(map->map.match()==null && map.conflict()));
        when(references.access("crm:pool:claim")).thenReturn(access("crm:pool:claim",null));
        assertThatThrownBy(()->service.claim("123",new Claim(UUID.randomUUID().toString(),1))).isInstanceOf(RequestValidationException.class).hasMessageContaining("员工");
        verify(store,never()).claim(any(),any(),any());
        verifyNoInteractions(pois);
    }
    @Test void legacyAdmissionVerifiesIdOnceAndNeverRequiresASecondSearchOrReview() {
        var c=new AmapAdmission(UUID.randomUUID().toString(),poi.id());
        when(pois.detail("T",poi.id())).thenReturn(poi);
        when(store.admitCandidate(any(),eq(c),eq(poi),eq("POI_080113"))).thenReturn(new Admission("123",poi.name()));
        assertThat(service.admit(c)).isEqualTo(new Admission("123",poi.name()));
        verify(pois).detail("T",poi.id());
        verifyNoMoreInteractions(pois);
        verify(store).admitCandidate(any(),eq(c),eq(poi),eq("POI_080113"));
        verify(store,never()).claim(any(),any(),any());
        verify(store,never()).submit(any(),any(),any(),any(),any());
    }
    @Test void legacyAdmissionNeedsVerifiedProviderDetailAndRejectsCrossProviderIds() {
        var c=new AmapAdmission(UUID.randomUUID().toString(),poi.id());
        when(pois.detail("T",poi.id())).thenReturn(new Poi(poi.id(),poi.name(),poi.address(),null,null,
                poi.areaCode(),poi.longitude(),poi.latitude(),"TIANDITU")).thenThrow(
                new com.rigour.shared.core.exception.BusinessException(com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE));
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        verify(store,never()).admitCandidate(any(),any(),any(),any());
    }
    @Test void incompleteNameSearchStillCannotAutoApproveALegacyEditableForm() throws java.io.IOException {
        var intake=new StorePoolService(references,null,store,pois,null,
                (name,photo)->new StorefrontRecognition.Result(StorefrontRecognition.Decision.MATCH,"一致"));
        var photo=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",photo);
        var page=new ArrayList<Poi>();page.add(poi);
        for(int i=1;i<20;i++)page.add(new Poi("X"+i,"其他门店"+i,"其他路"+i+"号",null,"080113",null,null,null));
        var proposal=new LeadCommand(UUID.randomUUID().toString(),poi.name(),poi.address(),poi.areaCode(),
                poi.longitude(),poi.latitude(),null,"POI_080113","GCJ02",poi.id());
        when(pois.searchPage("T",poi.name(),poi.areaCode(),1)).thenReturn(
                new StorePoiClient.PoiPage(List.of(poi),2),new StorePoiClient.PoiPage(page,21));
        when(store.submit(any(),eq(proposal),any(),any(),any())).thenReturn(mock(Lead.class));
        for(int i=0;i<2;i++)intake.submit(proposal,photo.toByteArray());
        verify(store,times(2)).submit(any(),eq(proposal),any(),any(),argThat(map->map.conflict() && map.match()==null));
        verify(pois,times(2)).searchPage("T",poi.name(),poi.areaCode(),1);
        verifyNoMoreInteractions(pois);
    }
    @Test void manualProposalNeverSearchesProvidersEvenWhenTheSignMatchesAndOldClientLacksFlag() throws java.io.IOException {
        var sign = mock(StorefrontRecognition.class);
        when(sign.recognize(anyString(),any())).thenReturn(new StorefrontRecognition.Result(StorefrontRecognition.Decision.MATCH,"一致"));
        var intake = new StorePoolService(references,mock(CrmEmployeeClient.class),store,pois,mock(StoreLifecycleService.class),sign);
        var proposal = new LeadCommand(UUID.randomUUID().toString(),"瑞盖成都分公司","博汇大厦1509",poi.areaCode(),
                BigDecimal.ONE,BigDecimal.ONE,null,"POI_080113","WGS84");
        when(store.submit(any(),eq(proposal),any(),any(),any())).thenReturn(mock(Lead.class));
        var photo = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",photo);
        intake.submit(proposal,photo.toByteArray());
        verify(store).submit(any(),eq(proposal),any(),any(),argThat(map -> map.match()==null && map.conflict()));
        verifyNoInteractions(pois);
    }
    @Test void unresolvedOriginalLeadReplayAndMismatchedSignNeedNoExternalNameSearch() {
        var intake = new StorePoolService(references,mock(CrmEmployeeClient.class),store,pois,mock(StoreLifecycleService.class),
                (name,photo)->new StorefrontRecognition.Result(StorefrontRecognition.Decision.MATCH,"一致"));
        var command=manual("330105","POI_080113","GCJ02");
        var resubmit = new Resubmit(2,command);
        when(store.storefrontPhoto(any(),eq("123"))).thenReturn(new StorefrontPhoto("image/png",new byte[]{1}));
        when(store.resubmit(any(),eq("123"),eq(resubmit),isNull(),eq(false),any(),any())).thenReturn(mock(Lead.class));
        when(store.mapCheckRedundant(any(),eq(command),eq("123"))).thenReturn(true,false);
        intake.resubmit("123",resubmit);
        var mismatch = new StorePoolService(references,mock(CrmEmployeeClient.class),store,pois,mock(StoreLifecycleService.class),
                (name,photo)->new StorefrontRecognition.Result(StorefrontRecognition.Decision.MISMATCH,"门头不符"));
        mismatch.resubmit("123",resubmit);
        verify(store,times(2)).resubmit(any(),eq("123"),eq(resubmit),isNull(),eq(false),any(),argThat(map -> map.conflict() && map.match()==null));
        verifyNoInteractions(pois);
    }
    @Test void replayedAdmissionShortCircuitsExternalProviderLookup() {
        var c = new AmapAdmission(UUID.randomUUID().toString(), poi.id());
        var existing = new Admission("123", poi.name());
        when(store.findAdmittedByRequest(any(), eq(c))).thenReturn(Optional.of(existing));
        assertThat(service.admit(c)).isEqualTo(existing);
        verifyNoInteractions(pois);
        verify(store, never()).admitCandidate(any(), any(), any(), any());
    }
    @Test void replayedAdmissionRejectsRevokedAreaWithoutCallingProvider() {
        var c = new AmapAdmission(UUID.randomUUID().toString(), poi.id());
        when(store.findAdmittedByRequest(any(), eq(c))).thenThrow(new AuthorizationDeniedException("admit-replay-area"));
        assertThatThrownBy(() -> service.admit(c)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(pois);
        verify(store, never()).admitCandidate(any(), any(), any(), any());
    }
    @Test void providerFailureOrMissingFieldsCannotBeAdmitted() {
        var c=new AmapAdmission(UUID.randomUUID().toString(),"B001");
        when(pois.detail("T","B001")).thenReturn(null);
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(RequestValidationException.class);
        when(pois.detail("T","B001")).thenReturn(new Poi("B001",poi.name(),null,null,"080113","330105",poi.longitude(),poi.latitude()));
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(RequestValidationException.class).hasMessageContaining("地址");
        when(pois.detail("T","B001")).thenThrow(new IllegalStateException("provider unavailable"));
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(IllegalStateException.class);
        verify(store,never()).admitCandidate(any(),any(),any(),any());
    }
    @Test void mismatchedPoiOrUnauthorizedCountyCannotBeAdmitted() {
        var c=new AmapAdmission(UUID.randomUUID().toString(),"B001");
        when(pois.detail("T","B001")).thenReturn(new Poi("B002",poi.name(),poi.address(),null,"080113","330105",poi.longitude(),poi.latitude()));
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(RequestValidationException.class);
        when(pois.detail("T","B001")).thenReturn(new Poi("B001",poi.name(),poi.address(),null,"080113","620102",poi.longitude(),poi.latitude()));
        assertThatThrownBy(()->service.admit(c)).isInstanceOf(RequestValidationException.class);
        verify(store,never()).admitCandidate(any(),any(),any(),any());
    }
    @Test void unmappedClassificationAndOversizedPublicPhoneDoNotBlockAVerifiedMapStore() {
        var c=new AmapAdmission(UUID.randomUUID().toString(),poi.id());
        when(pois.detail("T",poi.id())).thenReturn(new Poi(poi.id(),poi.name(),poi.address(),"8".repeat(51),
                poi.typeCode(),poi.areaCode(),poi.longitude(),poi.latitude()));
        when(references.storeTypeCodes("T")).thenReturn(Set.of());
        service.admit(c);
        verify(store).admitCandidate(any(),eq(c),eq(poi),isNull());
        verify(store,never()).submit(any(),any(),any(),any(),any());
    }
    @Test void citySearchExcludesOtherCitiesAndInvalidPositions() {
        when(pois.search("T","球馆","330100")).thenReturn(List.of(poi,
                new Poi("B002","宁波店","地址",null,"080113","330203",poi.longitude(),poi.latitude()),
                new Poi("B003","坏位置","地址",null,"080113","330105",new BigDecimal("181"),poi.latitude())));
        assertThat(service.intakeCandidates(" 球馆 ","330100")).containsExactly(poi);
        assertThatThrownBy(()->service.intakeCandidates("球馆","620100")).isInstanceOf(AuthorizationDeniedException.class);
        verify(pois,never()).search("T","球馆","620100");
    }
    @Test void manualSubmissionValidatesAreaClassificationAndCoordinateSystem() {
        assertThatThrownBy(()->service.submit(manual("620102","POI_080113","GCJ02"))).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.submit(manual("330100","POI_080113","GCJ02"))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.submit(manual("330105","UNKNOWN_TYPE","GCJ02"))).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.submit(manual("330105","POI_080113","BD09"))).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(store,pois);
    }
    @Test void readOnlyLibraryPermissionCannotCreateOrChangeStatus() {
        when(references.access("crm:lead:create")).thenThrow(new AuthorizationDeniedException("crm:lead:create"));
        assertThatThrownBy(()->service.intakeContext()).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.lookup("球馆","330105")).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.admit(new AmapAdmission(UUID.randomUUID().toString(),"B001"))).isInstanceOf(AuthorizationDeniedException.class);
        when(references.access("crm:store:manage")).thenThrow(new AuthorizationDeniedException("crm:store:manage"));
        assertThatThrownBy(()->service.businessStatus("123",new BusinessStatusChange(UUID.randomUUID().toString(),1,"CLOSED","现场已撤店",true))).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store,pois);
    }
    @Test void managementFlagRequiresManagementPermissionAndStateMustBeEnabled() {
        var owner=access("crm:store:status-write","1");
        when(references.access("crm:store:status-write")).thenReturn(owner);
        var c=new BusinessStatusChange(UUID.randomUUID().toString(),1,"TEMP_CLOSED","门头装修暂停营业",false);
        service.businessStatus("123",c);
        verify(store).businessStatus(any(),eq("123"),eq(c));
        clearInvocations(store);
        when(references.businessStatusCodes("T")).thenReturn(Set.of("OPEN"));
        assertThatThrownBy(()->service.businessStatus("123",c)).isInstanceOf(RequestValidationException.class).hasMessageContaining("字典");
        when(references.access("crm:store:manage")).thenThrow(new AuthorizationDeniedException("crm:store:manage"));
        assertThatThrownBy(()->service.businessStatus("123",new BusinessStatusChange(c.requestId(),1,"OPEN","恢复营业",true))).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(store);
    }
    @Test void reviewerCanFindExistingArchivesWithoutReceivingCreatePermission() {
        when(references.access("crm:lead:review")).thenReturn(access("crm:lead:review","1"));
        when(references.access("crm:lead:create")).thenThrow(new AuthorizationDeniedException("crm:lead:create"));
        service.reviewLookup(" 球馆 ","330105");
        verify(store).lookup(argThat(scope->"crm:lead:review".equals(scope.access().action())),eq("球馆"),eq("330105"));
        verify(references,never()).access("crm:lead:create");
        verifyNoInteractions(pois);
    }

}
