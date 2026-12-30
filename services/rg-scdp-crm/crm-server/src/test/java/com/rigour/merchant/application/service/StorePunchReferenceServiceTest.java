package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.PunchStoreReferences.*;
import static com.rigour.merchant.application.service.StorePunchReferenceService.nearest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.merchant.application.port.out.StorePoolStore.AddressCandidate;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class StorePunchReferenceServiceTest {
    private static final String OWN = "sales:track:own:read";
    private static final String MANAGE = "sales:location:sensitive:read";
    private static final String PUBLIC = "crm:pool:public-read";
    private static final String PRIVATE = "crm:pool:private-read";
    private static final String TEAM = "crm:pool:team-read";
    private static final Instant TIME = Instant.parse("2026-12-01T01:00:00Z");
    private final UUID tenant = UUID.randomUUID(), reader = UUID.randomUUID();
    private final StorePoolService pools = mock(StorePoolService.class);
    private final StorePoolStore stores = mock(StorePoolStore.class);
    private final StorePunchReferenceService service = new StorePunchReferenceService(pools, stores);

    private Point point(int accuracy) {
        return new Point(UUID.randomUUID(), new BigDecimal("116.403372"), new BigDecimal("39.917931"),
                BigDecimal.valueOf(accuracy), TIME);
    }

    private AddressCandidate north(Point p, double meters) {
        var delta = BigDecimal.valueOf(Math.toDegrees(meters / 6371008.8));
        return new AddressCandidate(" 参照门店 ", " 详细地址 ", p.longitude(), p.latitude().add(delta), "GCJ02");
    }

    @Test void checksUnroundedRadiusAndUsesOnlyNormalizedMapPositions() {
        var p = point(50);
        assertThat(nearest(p, List.of(north(p, 49.99))))
                .isEqualTo(new Match(p.punchId(), "参照门店", "详细地址", 50));
        assertThat(nearest(p, List.of(north(p, 50.01)))).isNull();
        assertThat(nearest(p, List.of(north(p, 0))).distanceMeters()).isZero();
        var gps = new AddressCandidate("GPS店", "地址", new BigDecimal("116.397128"),
                new BigDecimal("39.916527"), "WGS84");
        var unknown = new AddressCandidate("未知", "地址", p.longitude(), p.latitude(), "BD09");
        assertThat(nearest(p, List.of(unknown, gps))).isEqualTo(new Match(p.punchId(), "GPS店", "地址", 0));
        assertThat(nearest(p, List.of(unknown))).isNull();
    }

    @Test void rejectsTiesAndAccountsForSecondStoreBeyondFiftyMetersRegardlessOfOrder() {
        var p = point(3);
        assertThat(nearest(p, List.of(north(p, 3), north(p, 3)))).isNull();
        assertThat(nearest(p, List.of(north(p, 55), north(p, 46)))).isNull();
        assertThat(nearest(p, List.of(north(p, 46), north(p, 57))).distanceMeters()).isEqualTo(46);
        var coarse = point(40);
        assertThat(nearest(coarse, List.of(north(coarse, 95), north(coarse, 78), north(coarse, 39)))).isNull();
        assertThat(nearest(coarse, List.of(north(coarse, 80), north(coarse, 39))).distanceMeters()).isEqualTo(39);
    }

    private CallerIdentity caller(Set<String> permissions) {
        return new CallerIdentity("TENANT", reader, tenant, reader, null, UUID.randomUUID(), 1, 1, 1, Set.of(), permissions);
    }

    private StoreScope scope(UUID tenantId, UUID userId, String action, Set<String> permissions) {
        var access = new StoreAccessView(tenantId.toString(), userId.toString(), action, 1,
                "2", "E2", "销售", "10", permissions, List.of(), false, List.of());
        return new StoreScope(access, new AdminDivisionCatalog("v", "test", "test", List.of()), Map.of());
    }

    @Test void rejectsTheWholeBatchBeforeQueryingIfAnyPointIsInvalid() {
        var p = point(5);
        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(caller(Set.of(OWN, PUBLIC)));
            for (var invalid : List.of(point(0), point(-1), point(51),
                    new Point(p.punchId(), p.longitude(), p.latitude(), null, TIME),
                    new Point(p.punchId(), null, p.latitude(), p.accuracyMeters(), TIME),
                    new Point(p.punchId(), BigDecimal.ZERO, BigDecimal.ZERO, p.accuracyMeters(), TIME),
                    new Point(p.punchId(), p.longitude(), p.latitude(), p.accuracyMeters(), null))) {
                assertThatThrownBy(() -> service.lookup(List.of(p, invalid))).isInstanceOf(RequestValidationException.class);
            }
            assertThatThrownBy(() -> service.lookup(Collections.nCopies(MAX_BATCH + 1, p)))
                    .isInstanceOf(RequestValidationException.class);
        }
        verifyNoInteractions(pools, stores);
    }

    @Test void rejectsServiceIdentityOrMissingTrackPermissionAndReturnsNothingWithoutStoreAccess() {
        var input = List.of(point(8));
        var account = new CallerIdentity("SERVICE", reader, tenant, null, null, UUID.randomUUID(),
                1, 1, 0, Set.of(), Set.of(OWN, PUBLIC));
        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(account, caller(Set.of(PUBLIC)), caller(Set.of(OWN)));
            assertThatThrownBy(() -> service.lookup(input)).isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(() -> service.lookup(input)).isInstanceOf(AuthorizationDeniedException.class);
            assertThat(service.lookup(input)).isEmpty();
        }
        verifyNoInteractions(pools, stores);
    }

    @Test void scopesMustBelongToTheActualReaderTenantAndAction() {
        var permissions = Set.of(MANAGE, PUBLIC);
        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(caller(permissions));
            for (var wrong : List.of(scope(UUID.randomUUID(), reader, PUBLIC, permissions),
                    scope(tenant, UUID.randomUUID(), PUBLIC, permissions), scope(tenant, reader, PRIVATE, permissions))) {
                when(pools.scope(PUBLIC)).thenReturn(wrong);
                assertThatThrownBy(() -> service.lookup(List.of(point(8)))).isInstanceOf(AuthorizationDeniedException.class);
            }
        }
        verifyNoInteractions(stores);
    }

    @Test void usesOnlyGrantedViewsAndReturnsOnlyTheMatchingPunch() {
        var permissions = Set.of(MANAGE, PUBLIC, PRIVATE);
        var publicView = scope(tenant, reader, PUBLIC, permissions);
        var ownView = scope(tenant, reader, PRIVATE, permissions);
        when(pools.scope(PUBLIC)).thenReturn(publicView);
        when(pools.scope(PRIVATE)).thenReturn(ownView);
        var views = Map.of("PUBLIC", publicView, "MINE", ownView);
        var first = point(10);
        var second = point(20);
        when(stores.punchCandidates(views, second)).thenReturn(List.of(north(second, 12)));
        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(caller(permissions));
            assertThat(service.lookup(List.of(first, second)))
                    .containsExactly(new Match(second.punchId(), "参照门店", "详细地址", 12));
        }
        verify(stores).punchCandidates(views, first);
        verify(stores).punchCandidates(views, second);
        verify(pools, never()).scope(TEAM);
    }

    @Test void teamReadAloneCannotExpandPrivateStoreVisibility() {
        var permissions = Set.of(MANAGE, TEAM);
        when(pools.scope(TEAM)).thenReturn(scope(tenant, reader, TEAM, permissions));
        try (var auth = mockStatic(AuthorizationContext.class)) {
            auth.when(AuthorizationContext::requireCurrent).thenReturn(caller(permissions));
            assertThat(service.lookup(List.of(point(20)))).isEmpty();
        }
        verifyNoInteractions(stores);
    }
}
