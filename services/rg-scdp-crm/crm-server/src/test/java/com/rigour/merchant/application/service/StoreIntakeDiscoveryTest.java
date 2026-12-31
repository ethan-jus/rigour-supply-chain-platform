package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.api.v1.model.NearbyModels;
import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import com.rigour.shared.core.exception.RequestValidationException;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;

class StoreIntakeDiscoveryTest {
    final StoreReferenceClient references=mock(StoreReferenceClient.class);
    final StorePoolStore store=mock(StorePoolStore.class);
    final StorePoiClient pois=mock(StorePoiClient.class);
    final StorePoolService service=new StorePoolService(references,mock(CrmEmployeeClient.class),store,pois,mock(StoreLifecycleService.class), null);
    @BeforeEach void scope() {
        when(references.access("crm:lead:create")).thenReturn(new StoreAccessView("t","u","crm:lead:create",1,"e","E","销售","d",Set.of("crm:lead:create"),List.of(new StoreAccessView.Grant("SELF",List.of(),false,false,List.of(new StoreAccessView.Area("v","110101")))),false,List.of()));
        when(references.divisions()).thenReturn(new AdminDivisionCatalog("v","test","test",List.of(new AdminDivisionCatalog.Node("110101","东城区","COUNTY",null,"NORTH"),new AdminDivisionCatalog.Node("110102","西城区","COUNTY",null,"NORTH"))));
        when(store.intakeCandidates(any(),any())).thenAnswer(i->i.<List<Poi>>getArgument(1).stream().map(p->new IntakeCandidate(p,"NEW",null,null)).toList());
    }
    Poi poi(String area) {return new Poi("B01","台球馆","地址",null,"080113",area,new BigDecimal("116.4"),new BigDecimal("39.9"));}
    @Test void sameDistrictSimilarNamesUseOneKeywordAndOnlyFallbackForNoRelevantPrimaryResult() {
        var other=new Poi("A1","星球超市","星球台球俱乐部旁",null,null,"110101",BigDecimal.ONE,BigDecimal.ONE);
        var match=new Poi("T1","星球俱乐部","一路8号",null,null,"110101",BigDecimal.ONE,BigDecimal.ONE,"TIANDITU");
        when(pois.discover("t","星球","110101",null,null,null)).thenReturn(List.of(other),List.of(match));
        when(pois.afterMiss("t","星球","110101",null,null,null)).thenReturn(List.of(match));
        doAnswer(i->i.<List<Poi>>getArgument(1).stream()
                .map(p->new IntakeCandidate(p,"PUBLIC","12",null)).toList()).when(store).intakeCandidates(any(),any());
        for(int i=0;i<2;i++) assertThat(service.similarMap("星球台球俱乐部","110101").items())
                .extracting(c->c.poi().id()).containsExactly("T1");
        verify(pois,times(2)).discover("t","星球","110101",null,null,null);
        verify(pois).afterMiss("t","星球","110101",null,null,null);
        assertThat(service.similarMap("台球","110101").items()).isEmpty();
        assertThatThrownBy(()->service.similarMap("星球","110102")).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        verifyNoMoreInteractions(pois);
    }
    @Test void convertsDeviceGpsAndFiltersUnauthorizedAreaBeforeMatching() {
        when(pois.convertGps("t",116.0,39.0)).thenReturn(new NearbyModels.Coordinates(116.4,39.9,"GCJ02"));
        when(pois.around("t","",116.4,39.9,3000)).thenReturn(List.of(poi("110101"),poi("110102")));
        var result=service.discover(new IntakeQuery("",null,116.0,39.0,"WGS84",3000));
        assertThat(result.items()).singleElement().satisfies(r->assertThat(r.distanceMeters()).isZero());
        verify(store,times(1)).intakeCandidates(any(),any());
    }
    @Test void mapCoordinatesAreAlreadyGcjAndMustNotBeConvertedAgain() {
        when(pois.around("t","台球",116.4,39.9,3000)).thenReturn(List.of());
        service.discover(new IntakeQuery("台球",null,116.4,39.9,"GCJ02",3000));
        verify(pois,never()).convertGps(anyString(),anyDouble(),anyDouble());
    }
    @Test void expandedRadiiReachProviderWithinAuthorizedArea() {
        for (int radius : List.of(5000,10000,15000,20000)) {
            when(pois.around("t","台球",116.4,39.9,radius)).thenReturn(List.of(poi("110101"),poi("110102")));
            var result = service.discover(new IntakeQuery("台球",null,116.4,39.9,"GCJ02",radius));
            assertThat(result.items()).hasSize(1);
            verify(pois).around("t","台球",116.4,39.9,radius);
        }
        assertThatThrownBy(()->service.discover(new IntakeQuery("",null,116.4,39.9,"GCJ02",20001)))
                .isInstanceOf(RequestValidationException.class);
    }
    @Test void supportsTextSearchWithoutLocationButRequiresAuthorizedArea() {
        when(pois.search("t","台球","110101")).thenReturn(List.of(poi("110101"),poi("110102")));
        assertThat(service.discover(new IntakeQuery("台球","110101",null,null,null,null)).items()).hasSize(1);
        assertThatThrownBy(()->service.discover(new IntakeQuery("台球","110102",null,null,null,null))).isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
    }
    @Test void regionalAndRadiusSearchExcludeCategorySuggestionsButKeepNameAndAddressHits() {
        String term="ST 九弦";
        var point=poi("110101");
        var byName=new Poi("N","ＳＴ九弦（东城店）","别处",null,"080113",point.areaCode(),point.longitude(),point.latitude());
        var byAddress=new Poi("A","棋牌馆","st九弦广场8号",null,"080113",point.areaCode(),point.longitude(),point.latitude());
        var suggestions=List.of(point,byName,byAddress);
        when(pois.search("t",term,"110101")).thenReturn(suggestions);
        when(pois.around("t",term,116.4,39.9,3000)).thenReturn(suggestions);
        for (var q:List.of(new IntakeQuery(term,"110101",null,null,null,null),
                new IntakeQuery(term,"110101",116.4,39.9,"GCJ02",3000))) {
            assertThat(service.discover(q,true).items()).extracting(c -> c.poi().id()).containsExactly("N","A");
        }
        when(pois.search("t","云杉九弦台球馆","110101")).thenReturn(suggestions);
        assertThat(service.discover(new IntakeQuery("云杉九弦台球馆","110101",null,null,null,null),true).items()).isEmpty();
    }
    @Test void brandAndVenueRespectNumericBoundariesAndNeverFanOutSearches() {
        var p=poi("110101");
        var input=new ArrayList<Poi>();
        for (var n:List.of("小铁24h自助台球","小铁便利店","小铁羽毛球馆","49自助台球","四九台球馆","肆玖桌球","四十九中式台球","149台球","其他球馆")) {
            input.add(new Poi("B"+input.size(),n,"测试路49号",null,p.typeCode(),p.areaCode(),p.longitude(),p.latitude()));
        }
        when(pois.search("t","小铁台球","110101")).thenReturn(input);
        when(pois.around("t","49台球",116.4,39.9,3000)).thenReturn(input);
        assertThat(service.discover(new IntakeQuery("小铁台球","110101",null,null,null,null)).items())
                .extracting(c->c.poi().name()).containsExactly("小铁24h自助台球");
        assertThat(service.discover(new IntakeQuery("49台球","110101",116.4,39.9,"GCJ02",3000)).items())
                .extracting(c->c.poi().name()).containsExactly("49自助台球","四九台球馆","肆玖桌球","四十九中式台球");
        verify(pois).search("t","小铁台球","110101");
        verify(pois).around("t","49台球",116.4,39.9,3000);
        verifyNoMoreInteractions(pois);
        assertThat(StoreSearchTerm.of("28台球").matches("贰拾捌桌球", "街1号")).isTrue();
        assertThat(StoreSearchTerm.of("28台球").matches("128台球","街1号")).isFalse();
        assertThat(StoreSearchTerm.of("星·光台球").matches("星·光24h自助台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("49台球").matches("49万达台球馆", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("147台球").matches("147百汇台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("49台球").matches("49一号台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("49台球").matches("49 24h自助台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("49台球").matches("4924h自助台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("49台球").matches("14924h台球", "测试路1号")).isFalse();
        assertThat(StoreSearchTerm.of("49台球").matches("一百四十九台球", "测试路1号")).isFalse();
        assertThat(StoreSearchTerm.of("四十九台球").matches("49自助台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("147台球").matches("一百四十七台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("一百四十七台球").matches("147台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("小铁台球（万达店）").matches("小铁24h自助台球（万达店）", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("小铁台球（万达店）").matches("小铁24h自助台球（恒隆店）", "测试路1号")).isFalse();
        assertThat(StoreSearchTerm.of("ABC台球").matches("ＡＢＣ台球", "测试路1号")).isTrue();
        assertThat(StoreSearchTerm.of("ABC台球").matches("AB C台球", "测试路1号")).isTrue();
    }
    @Test void nearbyDiningReusesCategoryMatchesInTheSameBatchAndKeepsScopeAndDistanceChecks() {
        var tickets=mock(StoreCandidateTickets.class);
        when(tickets.issue(any(),any())).thenAnswer(i -> i.getArgument(1));
        var lookup=new StorePoolService(references,null,store,pois,null,null,tickets);
        var point=poi("110101");
        var lng=point.longitude();var lat=point.latitude();
        var restaurant=new Poi("A1","天坛餐厅","一路8号",null,null,"110101",lng,lat);
        var addressOnly=new Poi("A2","西街球房","饭店东侧50米",null,null,"110101",lng,lat);
        var otherDistrict=new Poi("A3","东街饭馆","三路8号",null,null,"110102",lng,lat);
        var tooFar=new Poi("A4","西城餐馆","四路8号",null,null,"110101",new BigDecimal("116.55"),lat);
        var backupRestaurant=new Poi("T1","南街饭馆","二路8号",null,null,"110101",lng,lat,"TIANDITU");
        when(pois.discover("t","饭店","110101",116.4,39.9,3000))
                .thenReturn(List.of(addressOnly,otherDistrict,tooFar,restaurant,restaurant),
                            List.of(backupRestaurant));
        var query=new IntakeQuery("饭店","110101",116.4,39.9,"GCJ02",3000);
        for (var expected:List.of(restaurant,backupRestaurant)) {
            assertThat(lookup.discover(query,true,true).items()).singleElement().satisfies(hit->{
                assertThat(hit.poi().id()).isEqualTo(expected.id());
                assertThat(hit.poi().provider()).isEqualTo(expected.provider());
                assertThat(hit.distanceMeters()).isZero();
                assertThat(hit.state()).isEqualTo("NEW");
            });
        }
        verify(pois,times(2)).discover("t","饭店","110101",116.4,39.9,3000);
        verifyNoMoreInteractions(pois);
        verify(tickets,times(2)).issue(any(),any());
    }
    @Test void nearbyCategoryNeverExpandsBrandsOrRegionLookups() {
        var diner=new Poi("T1","东街西餐厅","一路8号",null,null,"110101",BigDecimal.ONE,BigDecimal.ONE,"TIANDITU");
        for (var term:List.of("饭店","饭馆","餐馆","餐厅")) {
            assertThat(StoreSearchTerm.of(term).matchesNearby(diner)).isTrue();
            assertThat(StoreSearchTerm.of(term).matchesNearby(new Poi("B1","某球馆",term+"东侧",null,null,
                    "110101",BigDecimal.ONE,BigDecimal.ONE))).isFalse();
        }
        assertThat(StoreSearchTerm.of("天坛饭店").matchesNearby(new Poi("A","天坛餐厅","一路8号",null,null,
                "110101",BigDecimal.ONE,BigDecimal.ONE))).isFalse();
        when(pois.search("t","饭店","110101")).thenReturn(List.of(
                new Poi("A1","天坛餐厅","一路8号",null,null,"110101",BigDecimal.ONE,BigDecimal.ONE)));
        assertThat(service.discover(new IntakeQuery("饭店","110101",null,null,null,null)).items()).isEmpty();
        verify(pois).search("t","饭店","110101");
        verifyNoMoreInteractions(pois);
    }
    @Test void restaurantCategoryUsesActualProviderWithoutAlteringBrandOrAdmission() {
        var tickets=mock(StoreCandidateTickets.class);
        when(tickets.issue(any(),any())).thenAnswer(i -> i.getArgument(1));
        var lookup=new StorePoolService(references,null,store,pois,null,null,tickets);
        var batch=new ArrayList<Poi>();
        for(int i=0;i<20;i++) batch.add(new Poi("T"+i,i==0?"南门涮肉（测试店）":"小馆"+i,"街"+i+"号",null,null,
                "110101",new BigDecimal("116.4"),new BigDecimal("39.9"),"TIANDITU",null,i<17?"110101":"110102"));
        when(pois.discover("t","饭店","110101",116.4,39.9,3000)).thenReturn(batch);
        var hits=lookup.discover(new IntakeQuery("饭店","110101",116.4,39.9,"GCJ02",3000),true,true).items();
        assertThat(hits).hasSize(20).allSatisfy(hit->{
            assertThat(hit.state()).isEqualTo("NEW");
            assertThat(hit.poi().provider()).isEqualTo("TIANDITU");
            assertThat(hit.poi().tiandituTypeCode()).isNull();
            assertThat(hit.poi().typeCode()).isNull();
        });
        verify(tickets,times(20)).issue(any(),argThat(p->p.tiandituTypeCode()==null && p.typeCode()==null));
        when(pois.discover("t","南门涮肉","110101",116.4,39.9,3000)).thenReturn(batch);
        var branded=lookup.discover(new IntakeQuery("南门涮肉","110101",116.4,39.9,"GCJ02",3000),true,true).items();
        assertThat(branded).extracting(c->c.poi().id()).containsExactly("T0");
        verify(pois).discover("t","饭店","110101",116.4,39.9,3000);
        verify(pois).discover("t","南门涮肉","110101",116.4,39.9,3000);
        verifyNoMoreInteractions(pois);
    }
    @Test void diningCodesAreProviderSpecificAndNoNearbyAddressOnlyMatch() {
        var term=StoreSearchTerm.of("餐厅");
        for(String type:List.of("050117","050201","050300","060100;050101","010100|050100")) {
            assertThat(term.matchesNearby(new Poi("A","南门涮肉","门牌",null,type,
                    "110101",BigDecimal.ONE,BigDecimal.ONE))).isTrue();
        }
        for(String type:List.of("110101","050600","050700","060000","150000")) {
            assertThat(term.matchesNearby(new Poi("A","餐厅旁便利店","餐厅旁",null,type,
                    "110101",BigDecimal.ONE,BigDecimal.ONE))).isFalse();
        }
        for(String type:List.of("210301","220100","190113","050117")) {
            assertThat(term.matchesNearby(new Poi("T","餐厅旁营业厅","餐厅旁",null,null,
                    "110101",BigDecimal.ONE,BigDecimal.ONE,"TIANDITU",null,type))).isFalse();
        }
        assertThat(term.matchesNearby(new Poi("T","快食铺","一路口",null,null,
                "110101",BigDecimal.ONE,BigDecimal.ONE,"TIANDITU",null,"110200"))).isTrue();
    }
    @Test void nearbyUsesCurrentRadiusAndAreaAndCollapsesDuplicatePoiIds() {
        when(references.access("crm:lead:create")).thenReturn(new StoreAccessView("t","u","crm:lead:create",1,"e","E","销售","d",
                Set.of("crm:lead:create"),List.of(new StoreAccessView.Grant("SELF",List.of(),false,true,List.of())),false,List.of()));
        var valid=poi("110101");
        var outsideRadius=new Poi("B02","隔壁台球馆","门牌2",null,valid.typeCode(),valid.areaCode(),new BigDecimal("116.4013"),valid.latitude());
        var outsideArea=new Poi("B03","另一台球馆","门牌3",null,valid.typeCode(),"110102",valid.longitude(),valid.latitude());
        when(pois.around("t","",116.4,39.9,100)).thenReturn(List.of(outsideRadius,outsideArea,valid,valid));
        assertThat(service.discover(new IntakeQuery("","110101",116.4,39.9,"GCJ02",100)).items())
                .extracting(IntakeCandidate::poi).containsExactly(valid);
    }
    @Test void viewportIsFilteredByScopeAndExactCircleThenNearestTwentyAreIssuedTickets() {
        var tickets=mock(StoreCandidateTickets.class);
        when(tickets.issue(any(),any())).thenAnswer(i -> i.getArgument(1));
        var lookup=new StorePoolService(references,null,store,pois,null,null,tickets);
        var batch=new ArrayList<Poi>();
        for (int i=24;i>0;i--) batch.add(new Poi("T"+i,"南门涮肉（"+i+"分店）","一路"+i+"号",null,null,
                "110101",BigDecimal.valueOf(116.4+i/1000d),BigDecimal.valueOf(39.9),"TIANDITU"));
        batch.add(new Poi("NEAR","南门涮肉","无权限",null,null,"110102",
                BigDecimal.valueOf(116.4),BigDecimal.valueOf(39.9),"TIANDITU"));
        batch.add(new Poi("CORNER","南门涮肉","矩形角落",null,null,"110101",
                BigDecimal.valueOf(116.43),BigDecimal.valueOf(39.925),"TIANDITU"));
        batch.add(batch.get(23));
        when(pois.discover("t","南门涮肉","",116.4,39.9,3000)).thenReturn(batch);
        var items = lookup.discover(new IntakeQuery("南门涮肉","",116.4,39.9,"GCJ02",3000),true,true).items();
        assertThat(items).hasSize(20);
        for(int i=0;i<20;i++) assertThat(items.get(i).poi().id()).isEqualTo("T"+(i+1));
        verify(tickets,times(20)).issue(any(),any());
        verify(pois).discover("t","南门涮肉","",116.4,39.9,3000);
        verifyNoMoreInteractions(pois);
    }
    @Test void invalidOrForbiddenSearchDoesNotConsumeExternalQuota() {
        assertThatThrownBy(()->service.discover(new IntakeQuery("台球","110102",116.4,39.9,"GCJ02",3000)))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.discover(new IntakeQuery("台球","110101",null,null,null,100)))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.discover(new IntakeQuery("台球","110101",0d,0d,"GCJ02",100)))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->service.intakeLocation(0d,0d,"GCJ02")).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(pois,store);
    }
    @Test void rejectsPartialOrInvalidLocationRatherThanFallingBackToText() {
        for(var q:List.of(new IntakeQuery("台球","110101",116.4,null,"WGS84",3000),new IntakeQuery("",null,Double.NaN,39.0,"GCJ02",3000),new IntakeQuery("",null,116.4,39.9,"GCJ02",99999)))
            assertThatThrownBy(()->service.discover(q)).isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(pois,store);
    }

    @Test void unavailableLocationIsRetryableWithoutTreatingAnUnauthorizedAreaAsAnOutage() {
        assertThat(service.intakeContext().pendingLocationReviewEnabled()).isTrue();
        when(pois.resolve("t",116.4,39.9,"GCJ02")).thenReturn(
                new IntakeLocation("FAILED",null,null,null,null),
                new IntakeLocation("RESOLVED","地址","110102",116.4,39.9));
        assertThatThrownBy(()->service.intakeLocation(116.4,39.9,"GCJ02"))
                .isInstanceOfSatisfying(com.rigour.shared.core.exception.BusinessException.class,
                        e->assertThat(e.getErrorCode()).isEqualTo(com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE));
        assertThatThrownBy(()->service.intakeLocation(116.4,39.9,"GCJ02"))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
    }

    @Test void pendingLocationSkipsMapCheckAndRequiresAuthorizedAreaAndRealPoint() {
        when(references.storeTypeCodes("t")).thenReturn(Set.of("POI_080113"));
        var c = new LeadCommand(UUID.randomUUID().toString(),"店","测试路9号","110101",
                BigDecimal.TEN,BigDecimal.ONE,null,"POI_080113","GCJ02",null,true);
        service.submit(c);
        verify(store).submit(any(),eq(c),isNull(),any(),argThat(check->check.conflict() && check.match()==null));
        assertThatThrownBy(()->service.submit(new LeadCommand(c.requestId(),c.name(),c.address(),"110102",
                c.longitude(),c.latitude(),null,c.storeTypeCode(),"GCJ02",null,true)))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThatThrownBy(()->service.submit(new LeadCommand(c.requestId(),c.name(),c.address(),c.areaCode(),
                BigDecimal.ZERO,BigDecimal.ZERO,null,c.storeTypeCode(),"GCJ02",null,true)))
                .isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(pois);
    }
}
