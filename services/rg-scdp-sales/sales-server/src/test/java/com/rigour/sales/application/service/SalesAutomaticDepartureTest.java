package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.SalesVisitPolicyModels.CaptureRules;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository.LocationPointRow;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.VisitPolicy;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitTargetSnapshot;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SalesAutomaticDepartureTest {
    final Instant start=Instant.parse("2026-12-03T01:00:00Z");
    final UUID session=UUID.randomUUID();
    final VisitPolicy policy=new VisitPolicy(UUID.randomUUID(),"v","拜访",1,"PUBLISHED",false,true,500,0,0,true,600,30,
            new CaptureRules(true,100,true,false,false,true,500));
    final VisitTargetSnapshot target=new VisitTargetSnapshot(UUID.randomUUID(),"STORE",null,UUID.randomUUID(),null,"店","地址",new BigDecimal("116"),new BigDecimal("40"),null);
    LocationPointRow point(int seconds,String latitude,int accuracy,String source) {
        return new LocationPointRow(new BigDecimal("116"),new BigDecimal(latitude),BigDecimal.valueOf(accuracy),start.plusSeconds(seconds),start.plusSeconds(3600),source,"GOOD",session);
    }
    @Test void offlineUploadUsesOriginalObservationsAndAllNativePlatformsHaveTheSameRule() {
        for(String source:List.of("APP_GPS","APP_ANDROID_FUSED","APP_IOS_LOCATION","APP_HARMONY_LOCATION")) {
            var last=point(25,"40.006",10,source);
            var found=SalesWorkVisitService.confirmedDeparture(List.of(last,point(10,"40.006",10,source)),start,policy,target);
            assertThat(found).isEqualTo(last);
            assertThat(found.clientOccurredAt()).isNotEqualTo(found.serverReceivedAt());
        }
    }
    @Test void driftImprecisionLongGapsAndNetworkFixesCannotAutoEndAVisit() {
        for(var rows:List.of(
                List.of(point(10,"40.005",100,"APP_GPS"),point(30,"40.005",100,"APP_GPS")),
                List.of(point(10,"40.006",101,"APP_IOS_LOCATION"),point(30,"40.006",101,"APP_IOS_LOCATION")),
                List.of(point(10,"40.006",10,"APP_GPS"),point(90,"40.006",10,"APP_GPS")),
                List.of(point(10,"40.006",10,"APP_NETWORK"),point(30,"40.006",10,"APP_NETWORK")),
                List.of(point(10,"40.006",10,"APP_GPS"),point(20,"40.001",10,"APP_GPS"),point(30,"40.006",10,"APP_GPS"))))
            assertThat(SalesWorkVisitService.confirmedDeparture(rows,start,policy,target)).isNull();
    }
    @Test void unsetAccuracyLimitMatchesClientRulesButStillSubtractsReportedUncertainty() {
        var unrestricted=new VisitPolicy(policy.id(),"v","拜访",1,"PUBLISHED",false,true,500,0,0,true,600,30,
                new CaptureRules(true,null,true,false,false,true,500));
        var last=point(30,"40.009",150,"APP_HARMONY_LOCATION");
        assertThat(SalesWorkVisitService.confirmedDeparture(List.of(point(10,"40.009",150,"APP_HARMONY_LOCATION"),last),start,unrestricted,target)).isEqualTo(last);
        assertThat(SalesWorkVisitService.confirmedDeparture(List.of(point(10,"40.005",150,"APP_HARMONY_LOCATION"),point(30,"40.005",150,"APP_HARMONY_LOCATION")),start,unrestricted,target)).isNull();
    }
}
