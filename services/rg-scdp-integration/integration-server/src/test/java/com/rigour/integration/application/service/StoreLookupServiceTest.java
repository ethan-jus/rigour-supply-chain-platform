package com.rigour.integration.application.service;

import com.rigour.integration.application.port.out.*;
import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.shared.core.exception.BusinessException;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StoreLookupServiceTest {
    private final AmapPoiClient primary=mock(AmapPoiClient.class);
    private final ReverseGeocoder geocoder=mock(ReverseGeocoder.class);
    private final StoreMapBackup backup=mock(StoreMapBackup.class);
    private final StoreLookupService lookup=new StoreLookupService(primary,geocoder,backup);
    private final BigDecimal lng=new BigDecimal("116.31"),lat=new BigDecimal("39.94");
    @Test void primaryHitStopsAndPrimaryMissChecksBackupOnce() {
        var hit=new AmapPoiClient.NearbyPoi("B1","东城台球","大街8号",null,null,lng,lat,null,null,"110101");
        when(primary.searchText("台球","110101",1,20)).thenReturn(new AmapPoiClient.NearbyPoiPage(List.of(hit),1,20,21),
                new AmapPoiClient.NearbyPoiPage(List.of(),1,20,0));
        assertThat(lookup.search("台球","110101",null,null,null)).singleElement().satisfies(p->assertThat(p.provider()).isEqualTo("AMAP"));
        verifyNoInteractions(backup);
        when(backup.enabled()).thenReturn(true);
        var hit2=new Poi("T1","东城台球","大街8号",null,null,"110101",lng,lat,"TIANDITU");
        when(backup.search("台球","110101",null,null,null)).thenReturn(List.of(hit2));
        assertThat(lookup.search("台球","110101",null,null,null)).containsExactly(hit2);
        verify(backup).search("台球","110101",null,null,null);
        verify(primary,times(2)).searchText("台球","110101",1,20);
    }
    @Test void rejectedParametersAndDisabledBackupDoNotConsumeExtraCalls() {
        when(primary.searchText("台球","110101",1,20)).thenThrow(new AmapPoiException("AMAP_20000","invalid"),
                new AmapPoiException("AMAP_DAILY_LIMIT","quota"));
        for(int i=0;i<2;i++) assertThatThrownBy(()->lookup.search("台球","110101",null,null,null)).isInstanceOf(BusinessException.class);
        verify(backup,never()).search(any(),any(),any(),any(),any());
    }
    @Test void onlyOnRecoverableErrorsUseMatchingBackupOperationOnce() {
        when(backup.enabled()).thenReturn(true);
        when(primary.searchText("台球","110101",1,20)).thenThrow(new AmapPoiException("AMAP_DAILY_LIMIT","quota"));
        when(primary.searchAround("台球",lng,lat,3000,1,20)).thenThrow(new AmapPoiException("AMAP_HTTP_503","limited"));
        var hit=new Poi("td","东城台球","大街8号",null,null,"110101",lng,lat,"TIANDITU");
        when(backup.search("台球","110101",null,null,null)).thenReturn(List.of(hit));
        when(backup.search("台球","",lng,lat,3000)).thenReturn(List.of(hit));
        assertThat(lookup.search("台球","110101",null,null,null)).containsExactly(hit);
        assertThat(lookup.search("台球","",lng,lat,3000)).containsExactly(hit);
        when(geocoder.resolveGcj02(lng,lat)).thenReturn(ReverseGeocoder.GeocodeResult.failed("AMAP_CONNECTION_FAILED"));
        when(backup.reverse(lng,lat,"GCJ02")).thenReturn(new IntakeLocation("RESOLVED","大街8号","110101",116.31,39.94,"TIANDITU"));
        assertThat(lookup.reverse(lng,lat,"GCJ02").provider()).isEqualTo("TIANDITU");
        verify(backup).search("台球","110101",null,null,null);
        verify(backup).search("台球","",lng,lat,3000);
        verify(backup).reverse(lng,lat,"GCJ02");
    }
    @Test void punchAddressKeepsItsOwnFailureContextAndNeverSendsInvalidPointsToTheBackup() {
        when(backup.enabled()).thenReturn(true);
        when(geocoder.resolveGcj02(lng, lat)).thenReturn(ReverseGeocoder.GeocodeResult.failed("AMAP_20000"),
                ReverseGeocoder.GeocodeResult.failed("AMAP_DAILY_LIMIT"));
        when(backup.reverse(lng, lat, "GCJ02")).thenThrow(new StoreMapBackup.Unavailable(StoreMapBackup.Failure.LIMIT));
        assertThatThrownBy(() -> lookup.punchAddress(lng, lat)).isInstanceOf(BusinessException.class);
        verify(backup, never()).reverse(any(), any(), any());
        assertThatThrownBy(() -> lookup.punchAddress(lng, lat)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getMessage()).contains("打卡记录").doesNotContain("提报");
            assertThat(e.getDetails()).extracting(d -> d.reason()).containsExactly("AMAP_DAILY_LIMIT", "TIANDITU_LIMIT");
        });
        verify(backup).reverse(lng, lat, "GCJ02");
    }

    @Test void bothFailuresExposeTwoSafeReasonsOnly() {
        when(backup.enabled()).thenReturn(true);
        when(primary.searchText("台球","110101",1,20)).thenThrow(new AmapPoiException("AMAP_10026","private"));
        when(backup.search(any(),any(),any(),any(),any())).thenThrow(new StoreMapBackup.Unavailable(StoreMapBackup.Failure.LIMIT));
        assertThatThrownBy(()->lookup.search("台球","110101",null,null,null)).isInstanceOfSatisfying(BusinessException.class,e->{
            assertThat(e.getDetails()).extracting(d->d.reason()).containsExactly("AMAP_10026","TIANDITU_LIMIT");
            assertThat(e.getDetails().toString()).doesNotContain("private");
        });
    }
}
