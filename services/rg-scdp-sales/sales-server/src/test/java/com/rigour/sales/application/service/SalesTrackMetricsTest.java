package com.rigour.sales.application.service;
import static org.assertj.core.api.Assertions.assertThat;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository.LocationPointRow;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitSnapshot;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
class SalesTrackMetricsTest {
    static final Instant BASE=Instant.parse("2026-11-12T01:00:00Z");
    static final UUID SESSION=UUID.randomUUID();
    LocationPointRow point(int seconds, double latitude, UUID session, String quality) {
        return new LocationPointRow(BigDecimal.valueOf(116),BigDecimal.valueOf(latitude),BigDecimal.valueOf(10),BASE.plusSeconds(seconds),BASE.plusSeconds(3600),"APP_NATIVE",quality,session);
    }
    @Test void anIsolatedCoarseFixIsNeverAVertexButDoesNotSplitACorroboratedRoute() {
        for (String source : List.of("APP_IOS_LOCATION", "APP_HARMONY_LOCATION", "APP_GPS", "APP_ANDROID_FUSED")) {
            var rows = new java.util.ArrayList<LocationPointRow>();
            for (int i = 0; i <= 7; i++) {
                var lat = BigDecimal.valueOf(40 + i * .0004);
                var lng = BigDecimal.valueOf(116);
                var at = BASE.plusSeconds(i == 7 ? 390 : i * 5L);
                List<String> proof = switch (i) {
                    case 2 -> List.of("0", "1", "2");
                    case 5 -> List.of("2", "4");
                    case 6 -> List.of("4", "5");
                    case 7 -> List.of("5", "7");
                    default -> List.of();
                };
                rows.add(new LocationPointRow(lng, lat, BigDecimal.valueOf(i == 3 ? 25.7 : 5),
                        at, at, source, "ACCEPTED", SESSION, true, Integer.toString(i), proof, lng, lat));
            }
            var result = SalesTrackMetrics.calculate(rows, 5);
            assertThat(result.legs()).hasSize(1);
            assertThat(result.legs().getFirst().points()).hasSize(5);
            assertThat(result.distanceMeters()).isBetween(221, 223);
            assertThat(result.gaps()).hasSize(1);
        }
    }
    @Test void missingIsNotZeroButStationaryIsMeasuredZero() {
        assertThat(SalesTrackMetrics.calculate(List.of(),60).available()).isFalse();
        var result=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(60,40.00003,SESSION,"ACCEPTED")),60);
        assertThat(result.available()).isTrue();assertThat(result.distanceMeters()).isZero();assertThat(result.trackedMinutes()).isEqualTo(1);
    }
    @Test void networkObservationsNeitherBreakPreciseEdgesNorBridgeMissingPreciseSamples() {
        var rows = new java.util.ArrayList<LocationPointRow>();
        var lng = BigDecimal.valueOf(116);
        for (int i = 0; i <= 4; i++) {
            var at = BASE.plusSeconds(i == 4 ? 100 : 15L * i);
            var lat = BigDecimal.valueOf(40 + i * .0003);
            var proof = i == 2 ? List.of("0","1","2") : i > 2 ? List.of(Integer.toString(i-1),Integer.toString(i)) : List.<String>of();
            rows.add(new LocationPointRow(lng,lat,BigDecimal.valueOf(5),at,at,"APP_GPS","ACCEPTED",SESSION,true,Integer.toString(i),proof,lng,lat));
            rows.add(new LocationPointRow(lng,BigDecimal.valueOf(42),BigDecimal.valueOf(80),at.plusSeconds(10),at.plusSeconds(10),"APP_NETWORK","ACCEPTED",SESSION,true,"n"+i,List.of(),lng,BigDecimal.valueOf(42)));
        }
        var result = SalesTrackMetrics.calculate(rows,5);
        assertThat(result.legs()).hasSize(1);
        assertThat(result.distanceMeters()).isBetween(99,101);
        assertThat(result.gaps()).hasSize(1);
    }
    @Test void itineraryIncludesCheckInAndTravelButExcludesDwellAndMissingSamples() {
        var rows = List.of(point(0, 40, SESSION, "ACCEPTED"), point(60, 40.001, SESSION, "ACCEPTED"),
                point(120, 40.002, SESSION, "ACCEPTED"), point(180, 40.004, SESSION, "ACCEPTED"));
        var edges = SalesTrackMetrics.calculate(rows, 60).observedEdges();
        var first = visit(60, 120);
        var second = visit(180, 240);
        var third = visit(400, 500);
        var segments = SalesWorkAttendanceService.travelSegments(List.of(first, second, third), Map.of(), edges, BASE);
        assertThat(segments).hasSize(3);
        assertThat(segments.getFirst().fromVisitId()).isNull();
        assertThat(segments.getFirst().toVisitId()).isEqualTo(first.id());
        assertThat(segments.get(1).fromVisitId()).isEqualTo(first.id());
        assertThat(segments.getFirst().distanceMeters()).isEqualTo(111);
        assertThat(segments.get(1).distanceMeters()).isEqualTo(222);
        assertThat(segments.getLast().distanceSource()).isEqualTo("UNAVAILABLE");
        assertThat(segments.stream().mapToInt(s -> s.distanceMeters()).sum()).isEqualTo(333);
    }

    @Test void storeStraightDistanceUsesSnapshotsEvenWithoutGpsOrDepartureAndDoesNotAddCheckIn() {
        var first = visit(60, 120);
        var second = visit(180, 240);
        var third = visit(300, 360);
        when(second.checkedOutAt()).thenReturn(null);
        var a = mock(com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitTargetSnapshot.class);
        var b = mock(com.rigour.sales.application.port.out.SalesWorkVisitRepository.VisitTargetSnapshot.class);
        when(a.longitude()).thenReturn(BigDecimal.valueOf(116));
        when(a.latitude()).thenReturn(BigDecimal.valueOf(40));
        when(b.longitude()).thenReturn(BigDecimal.valueOf(116));
        when(b.latitude()).thenReturn(BigDecimal.valueOf(40.001));
        var segments = SalesWorkAttendanceService.travelSegments(List.of(first, second, third),
                Map.of(first.id(), a, second.id(), b, third.id(), a), List.of(), BASE);
        assertThat(segments).hasSize(3);
        assertThat(segments.getFirst().straightDistanceMeters()).isNull();
        assertThat(segments.subList(1, 3)).extracting(s -> s.straightDistanceMeters()).containsExactly(111, 111);
        assertThat(segments).allMatch(s -> s.distanceMeters() == 0 && s.distanceSource().equals("UNAVAILABLE"));
        assertThat(SalesTrackMetrics.storeDistance(null, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)).isNull();
        assertThat(SalesTrackMetrics.storeDistance(BigDecimal.ZERO, BigDecimal.valueOf(91), BigDecimal.ONE, BigDecimal.ONE)).isNull();
    }

    @Test void referenceLinesBridgeOnlyUnmeasuredSameSessionSamplesInSamplingOrderWithoutMileage() {
        var a = point(0,40,SESSION,"ACCEPTED");
        var b = point(60,40.001,SESSION,"ACCEPTED");
        var c = point(600,40.002,SESSION,"ACCEPTED");
        var d = point(660,40.003,SESSION,"ACCEPTED");
        var rows = List.of(d,b,a,c);
        var metrics = SalesTrackMetrics.calculate(rows,60);
        var references = SalesTrackMetrics.references(rows, metrics);
        assertThat(references).hasSize(1);
        assertThat(references.getFirst().points()).extracting(p -> p.clientOccurredAt())
                .containsExactly(b.clientOccurredAt(), c.clientOccurredAt());
        assertThat(metrics.distanceMeters()).isBetween(221,223);
        assertThat(references.getFirst().points()).allMatch(p -> p.serverReceivedAt().equals(BASE.plusSeconds(3600)));
    }
    @Test void referencesNeverBridgeResumeUnknownSessionsOrImpossibleJumps() {
        var a = point(0,40,SESSION,"ACCEPTED");
        for (var b : List.of(point(600,40.001,UUID.randomUUID(),"ACCEPTED"),
                point(600,40.001,null,"ACCEPTED"), point(1,41,SESSION,"ACCEPTED"),
                point(600,40.001,SESSION,"REJECTED"))) {
            var rows=List.of(a,b);
            assertThat(SalesTrackMetrics.references(rows,SalesTrackMetrics.calculate(rows,5))).isEmpty();
        }
    }
    @Test void referencesExplainUnconfirmedMovementButExcludeCoarseNetworkEvidence() {
        var a = point(0,40,SESSION,"ACCEPTED");
        var b = point(600,40.001,SESSION,"ACCEPTED");
        var rows=List.of(a,b);
        var metrics=SalesTrackMetrics.calculate(rows,5);
        assertThat(metrics.available()).isFalse();
        assertThat(SalesTrackMetrics.references(rows,metrics)).hasSize(1);
        for(var coarse : List.of(
                new LocationPointRow(b.longitude(),b.latitude(),BigDecimal.valueOf(500),b.clientOccurredAt(),b.serverReceivedAt(),"APP_NATIVE","ACCEPTED",SESSION),
                new LocationPointRow(b.longitude(),b.latitude(),BigDecimal.TEN,b.clientOccurredAt(),b.serverReceivedAt(),"APP_NETWORK","ACCEPTED",SESSION))) {
            var filtered=List.of(a,coarse);
            assertThat(SalesTrackMetrics.references(filtered,SalesTrackMetrics.calculate(filtered,5))).isEmpty();
        }
    }

    private static VisitSnapshot visit(int arrival, int departure) {
        var visit = mock(VisitSnapshot.class);
        when(visit.id()).thenReturn(UUID.randomUUID());
        when(visit.checkedInAt()).thenReturn(BASE.plusSeconds(arrival));
        when(visit.checkedOutAt()).thenReturn(BASE.plusSeconds(departure));
        return visit;
    }
    @Test void offlineArrivalOrderDoesNotChangeDistanceOrUseServerDuration() {
        var result=SalesTrackMetrics.calculate(List.of(point(60,40.001,SESSION,"ACCEPTED"),point(0,40,SESSION,"ACCEPTED")),60);
        assertThat(result.distanceMeters()).isBetween(110,112);assertThat(result.trackedMinutes()).isEqualTo(1);
    }
    @Test void gapsSessionsAndRejectedPointsCannotBeBridged() {
        for(var rows:List.of(
            List.of(point(0,40,SESSION,"ACCEPTED"),point(600,40.01,SESSION,"ACCEPTED")),
            List.of(point(0,40,SESSION,"ACCEPTED"),point(60,40.01,UUID.randomUUID(),"ACCEPTED")),
            List.of(point(0,40,SESSION,"ACCEPTED"),point(30,40.001,SESSION,"REJECTED"),point(60,40.002,SESSION,"ACCEPTED")))) {
            var result=SalesTrackMetrics.calculate(rows,60);assertThat(result.available()).isFalse();assertThat(result.distanceMeters()).isZero();assertThat(result.legs()).isEmpty();
        }
    }
    @Test void impossibleJumpCreatesGapAndWalkingAccumulatesBeyondAccuracy() {
        var jump=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(1,41,SESSION,"ACCEPTED")),60);
        assertThat(jump.gaps().getFirst().reason()).isEqualTo("IMPLAUSIBLE_SPEED");assertThat(jump.available()).isFalse();
        var walk=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(10,40.00005,SESSION,"ACCEPTED"),point(20,40.0002,SESSION,"ACCEPTED")),60);
        assertThat(walk.distanceMeters()).isBetween(21,23);
    }
    @Test void overlappingUncertaintyDoesNotDrawOrAccumulateIndoorDrift() {
        var result=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(60,40.00012,SESSION,"ACCEPTED"),point(120,39.99988,SESSION,"ACCEPTED"),point(180,40,SESSION,"ACCEPTED")),60);
        assertThat(result.available()).isTrue(); assertThat(result.distanceMeters()).isZero();
        assertThat(result.legs()).isEmpty(); assertThat(result.trackedMinutes()).isEqualTo(3);
    }
    @Test void drawnRouteUsesTheSameMovementAnchorsAsMileage() {
        var result=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(60,40.00012,SESSION,"ACCEPTED"),point(120,40.0003,SESSION,"ACCEPTED")),60);
        assertThat(result.legs()).hasSize(1); assertThat(result.legs().getFirst().points()).hasSize(2);
        assertThat(result.distanceMeters()).isBetween(33,34);
    }
    @Test void qualityClassificationFollowsThePublishedPolicyNotAnotherHardcodedLimit() {
        var a=new LocationPointRow(BigDecimal.valueOf(116),BigDecimal.valueOf(40),BigDecimal.valueOf(120),BASE,BASE,"APP_NATIVE","ACCEPTED",SESSION);
        var b=new LocationPointRow(BigDecimal.valueOf(116),BigDecimal.valueOf(40.003),BigDecimal.valueOf(120),BASE.plusSeconds(60),BASE,"APP_NATIVE","ACCEPTED",SESSION);
        assertThat(SalesTrackMetrics.calculate(List.of(a,b),60).distanceMeters()).isBetween(333,334);
    }
    @Test void coarseIsolatedExcursionIsNotDrawnOrCounted() {
        var coarse=new LocationPointRow(BigDecimal.valueOf(116),BigDecimal.valueOf(40.001),BigDecimal.valueOf(40),BASE.plusSeconds(60),BASE,"APP_NATIVE","ACCEPTED",SESSION);
        var before=point(0,40,SESSION,"ACCEPTED");
        assertThat(SalesTrackMetrics.calculate(List.of(before,coarse),60).distanceMeters()).isZero();
        var result=SalesTrackMetrics.calculate(List.of(before,coarse,point(120,40,SESSION,"ACCEPTED")),60);
        assertThat(result.distanceMeters()).isZero(); assertThat(result.legs()).isEmpty(); assertThat(result.rejected()).isEqualTo(1);
    }
    @Test void preciseReturnTripRemainsRealMileage() {
        var result=SalesTrackMetrics.calculate(List.of(point(0,40,SESSION,"ACCEPTED"),point(60,40.001,SESSION,"ACCEPTED"),point(120,40,SESSION,"ACCEPTED")),60);
        assertThat(result.distanceMeters()).isBetween(221,223); assertThat(result.legs().getFirst().points()).hasSize(3);
    }
    @Test void isolatedPointOverlappingNeighboursCannotEscapeAnOlderAnchor() {
        var anchor=point(0,40,SESSION,"ACCEPTED");
        var before=point(60,40.0001,SESSION,"ACCEPTED");
        var excursion=point(120,40.00025,SESSION,"ACCEPTED");
        var after=point(180,40.0001,SESSION,"ACCEPTED");
        var result=SalesTrackMetrics.calculate(List.of(anchor,before,excursion,after),60);
        assertThat(result.distanceMeters()).isZero(); assertThat(result.legs()).isEmpty();
        assertThat(result.rejected()).isEqualTo(1); assertThat(result.trackedMinutes()).isEqualTo(3);
        var walk=SalesTrackMetrics.calculate(List.of(anchor,before,excursion,point(180,40.0004,SESSION,"ACCEPTED")),60);
        assertThat(walk.distanceMeters()).isBetween(27,29); assertThat(walk.legs()).hasSize(1);
    }
}
