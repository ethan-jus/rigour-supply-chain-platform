package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.rigour.sales.application.port.out.AmapPoiClient.NearbyPoi;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class SalesNearbyDistanceTest {
    @Test void usesActualCenterInsteadOfAnOlderProviderDistance() {
        var lng = new BigDecimal("120.1");
        var lat = new BigDecimal("30.2");
        var poi = new NearbyPoi("P1", "门店", "", "", "", lng, lat, BigDecimal.TEN, "", "", "");
        assertThat(SalesWorkVisitService.nearbyDistance(lng, lat, poi)).isZero();
        assertThat(SalesWorkVisitService.nearbyDistance(lng, new BigDecimal("30.201"), poi))
                .isEqualByComparingTo("111.19");
        var missing = new NearbyPoi("P2", "无位置", "", "", "", null, lat, BigDecimal.TEN, "", "", "");
        assertThat(SalesWorkVisitService.nearbyDistance(lng, lat, missing)).isNull();
    }
}
