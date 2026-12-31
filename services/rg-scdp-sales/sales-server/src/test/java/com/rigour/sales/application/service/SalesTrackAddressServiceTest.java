package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.*;
import com.rigour.sales.application.port.out.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;
import com.rigour.sales.application.service.SalesWorkAttendanceService.AuthorizedPunches;
import com.rigour.merchant.api.v1.model.PunchStoreReferences.Match;
import org.junit.jupiter.api.Test;

class SalesTrackAddressServiceTest {
    final SalesWorkAttendanceService attendance = mock(SalesWorkAttendanceService.class);
    final AmapPoiClient maps = mock(AmapPoiClient.class);
    final PunchAddressHistory history = mock(PunchAddressHistory.class);
    final PunchStoreClient stores = mock(PunchStoreClient.class);
    final UUID tenant = UUID.randomUUID(), employee = UUID.randomUUID();
    final SalesTrackAddressService service = new SalesTrackAddressService(attendance, maps, stores, history);
    final LocalDate date = LocalDate.of(2026, 11, 17);
    @Test void deniedTrackNeverCallsProvider() {
        when(attendance.ownPunches(date)).thenThrow(new IllegalStateException("denied"));
        assertThatThrownBy(() -> service.ownPunchAddresses(date)).hasMessage("denied");
        verifyNoInteractions(maps, stores, history);
    }
    @Test void sameLocationIsResolvedOnceAndMissingLocationRemainsExplicit() {
        var lng = new BigDecimal("120.1"); var lat = new BigDecimal("30.2");
        var punches = List.of(new TrackPunchView("CHECK_IN", null, null, lng, lat, null, "VALID",null,null,null,false),
                new TrackPunchView("CHECK_OUT", null, null, lng, lat, null, "VALID",null,null,null,false),
                new TrackPunchView("CHECK_IN", null, null, null, null, null, "MISSING",null,null,null,false));
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,punches));
        when(maps.reverseGcj02(lng, lat)).thenReturn(new AmapPoiClient.Address("RESOLVED", "附近", "真实地址"));
        var result = service.ownPunchAddresses(date);
        assertThat(result).extracting(SalesTrackAddressService.PunchAddress::key).containsExactly("punch-0", "punch-1", "punch-2");
        assertThat(result).extracting(SalesTrackAddressService.PunchAddress::address).containsExactly("真实地址", "真实地址", "");
        assertThat(result.get(2).status()).isEqualTo("NO_LOCATION");
        verify(maps, times(1)).reverseGcj02(lng, lat);
    }
    @Test void groupsEqualCoordinatesOnFailureAndDoesNotReuseAnAdjacentAddress() {
        var lng = new BigDecimal("120.1"); var lat = new BigDecimal("30.2");
        var adjacent = new BigDecimal("120.100001");
        var punches = List.of(
                new TrackPunchView("CHECK_IN", null, null, lng, lat, null, "VALID",null,null,null,false),
                new TrackPunchView("CHECK_OUT", null, null, lng.setScale(6), lat.setScale(7), null, "VALID",null,null,null,false),
                new TrackPunchView("CHECK_IN", null, null, adjacent, lat, null, "VALID",null,null,null,false));
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,punches));
        when(maps.reverseGcj02(lng, lat)).thenThrow(new AmapPoiException("offline"));
        when(maps.reverseGcj02(adjacent, lat)).thenReturn(new AmapPoiClient.Address("RESOLVED", "", "另一个地点"));
        assertThat(service.ownPunchAddresses(date)).extracting(SalesTrackAddressService.PunchAddress::address)
                .containsExactly("", "", "另一个地点");
        verify(maps).reverseGcj02(lng, lat);
        verify(maps).reverseGcj02(adjacent, lat);
        verifyNoMoreInteractions(maps);
    }
    @Test void providerFailureDoesNotInventAnAddress() {
        var lng = BigDecimal.ONE; var lat = BigDecimal.TEN;
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,List.of(new TrackPunchView("CHECK_IN", null, null, lng, lat, null, "VALID",null,null,null,false))));
        when(maps.reverseGcj02(lng, lat)).thenThrow(new AmapPoiException("offline"));
        assertThat(service.ownPunchAddresses(date).get(0).status()).isEqualTo("UNAVAILABLE");
        assertThat(service.ownPunchAddresses(date).get(0).address()).isEmpty();
    }

    private TrackPunchView punch(int accuracy) {
        return new TrackPunchView("CHECK_IN", null, Instant.parse("2026-12-29T01:00:00Z"),
                new BigDecimal("120.1"),new BigDecimal("30.2"),BigDecimal.valueOf(accuracy),
                "VALID",null,UUID.randomUUID(),true,true);
    }

    @Test void managerSeesNearbyReferenceOnlyForAuthorizedPunchAndGoodAccuracy() {
        var good=punch(20);
        var poor=punch(70);
        when(attendance.managementPunches(employee,date)).thenReturn(new AuthorizedPunches(tenant,employee,List.of(good,poor)));
        when(stores.lookup(anyList())).thenReturn(List.of(new Match(good.punchId(),"甲店","人民路12号",12),
                new Match(poor.punchId(),"越界响应","不应使用",1)));
        when(history.previous(tenant,employee,poor)).thenReturn(Optional.of("历史精确点"));
        var rows=service.managementPunchAddresses(employee,date);
        assertThat(rows.getFirst().key()).isEqualTo(good.punchId().toString());
        assertThat(rows.getFirst().address()).contains("甲店附近","12 米","门店地址");
        assertThat(rows.getFirst().source()).isEqualTo("STORE_NEARBY");
        assertThat(rows.getFirst().distanceMeters()).isEqualTo(12);
        assertThat(rows.getLast().source()).isEqualTo("HISTORY");
        assertThat(rows.getLast().address()).isEqualTo("历史精确点");
        verify(history).previous(tenant,employee,poor);
        verifyNoMoreInteractions(history);
        verifyNoInteractions(maps);
    }

    @Test void unavailableCrmUsesPersonalHistoryThenOnlyPersistsSuccessfulReverseGeocode() {
        var fix = punch(10);
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,List.of(fix)));
        when(stores.lookup(anyList())).thenThrow(new org.springframework.web.client.RestClientException("offline"));
        when(history.previous(tenant,employee,fix)).thenReturn(Optional.empty(),Optional.of("实际点"));
        when(maps.reverseGcj02(fix.longitude(),fix.latitude())).thenReturn(new AmapPoiClient.Address("RESOLVED","","实际点"));
        var first=service.ownPunchAddresses(date).getFirst();
        assertThat(first.punchId()).isEqualTo(fix.punchId());
        assertThat(first.key()).isEqualTo("punch-0");
        assertThat(first.source()).isEqualTo("AMAP");
        assertThat(service.ownPunchAddresses(date).getFirst().source()).isEqualTo("HISTORY");
        verify(maps,times(1)).reverseGcj02(fix.longitude(),fix.latitude());
        verify(history,times(1)).remember(tenant,employee,fix,"实际点");
    }

    @Test void backupIsLabelledAndNeverStoredUnderThePrimaryProvidersRetentionPolicy() {
        var fix = punch(20);
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant, employee, List.of(fix)));
        when(maps.reverseGcj02(fix.longitude(),fix.latitude()))
                .thenReturn(new AmapPoiClient.Address("RESOLVED", null, "示例路", "TIANDITU"),
                        new AmapPoiClient.Address("RESOLVED", null, "未知", "UNKNOWN"),
                        new AmapPoiClient.Address("RESOLVED", null, "旧响应", null));
        var resolved = service.ownPunchAddresses(date).getFirst();
        assertThat(resolved.source()).isEqualTo("TIANDITU");
        assertThat(resolved.address()).isEqualTo("示例路");
        assertThat(service.ownPunchAddresses(date).getFirst().status()).isEqualTo("UNAVAILABLE");
        verify(history, never()).remember(any(),any(),any(),any());
        assertThat(service.ownPunchAddresses(date).getFirst().source()).isEqualTo("AMAP");
        verify(history).remember(tenant,employee,fix,"旧响应");
    }

    @Test void providerFailureNeverBecomesAStoredAddressOrBlocksCoordinates() {
        var fix = punch(20);
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,List.of(fix)));
        when(maps.reverseGcj02(any(),any())).thenThrow(new AmapPoiException("over quota"));
        assertThat(service.ownPunchAddresses(date).getFirst().status()).isEqualTo("UNAVAILABLE");
        verify(history,never()).remember(any(),any(),any(),any());
    }

    @Test void missingServiceInstancesStillLeaveThePunchVisible() {
        var fix = punch(15);
        when(attendance.ownPunches(date)).thenReturn(new AuthorizedPunches(tenant,employee,List.of(fix)));
        when(stores.lookup(anyList())).thenThrow(new IllegalStateException("no CRM instances"));
        when(history.previous(tenant,employee,fix)).thenReturn(Optional.of("本人历史"),Optional.empty());
        when(maps.reverseGcj02(any(),any())).thenThrow(new IllegalStateException("no Integration instances"));
        assertThat(service.ownPunchAddresses(date).getFirst().source()).isEqualTo("HISTORY");
        var missing = service.ownPunchAddresses(date).getFirst();
        assertThat(missing.status()).isEqualTo("UNAVAILABLE");
        assertThat(missing.punchId()).isEqualTo(fix.punchId());
        verify(history,never()).remember(any(),any(),any(),any());
    }

    @Test void managerDeniedBeforeAnyLookup() {
        when(attendance.managementPunches(employee,date)).thenThrow(new IllegalStateException("denied"));
        assertThatThrownBy(()->service.managementPunchAddresses(employee,date)).hasMessage("denied");
        verifyNoInteractions(maps,stores,history);
    }
}
