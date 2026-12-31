package com.rigour.integration.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.integration.application.port.out.AmapPoiClient;
import com.rigour.integration.application.port.out.AmapPoiException;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.integration.application.port.out.ReverseGeocoder;
import com.rigour.integration.application.service.StoreLookupService;
import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AmapControllerTest {
    final AmapPoiClient pois = mock(AmapPoiClient.class);
    final ReverseGeocoder geocoder = mock(ReverseGeocoder.class);
    final StoreLookupService lookup = mock(StoreLookupService.class);
    final AmapController controller = new AmapController(pois, geocoder, lookup, false);

    void actor(String scope, Set<String> permissions) throws Exception {
        actor(scope, permissions, UUID.randomUUID());
    }
    void actor(String scope, Set<String> permissions, UUID id) throws Exception {
        var setter = AuthorizationContext.class.getDeclaredMethod("set", CallerIdentity.class);
        setter.setAccessible(true);
        setter.invoke(null, new CallerIdentity(scope, id, id, "SERVICE".equals(scope) ? null : id,
                null, UUID.randomUUID(), 1, 1, "SERVICE".equals(scope) ? 0 : 1, Set.of(), permissions));
    }

    @AfterEach void clear() throws Exception {
        var clear = AuthorizationContext.class.getDeclaredMethod("clear");
        clear.setAccessible(true);
        clear.invoke(null);
    }

    @Test void onlyTheSignedSalesCallerCanRequestPunchLookupAndTheBackupRequiresAnOptIn() throws Exception {
        var enabled = new AmapController(pois, geocoder, lookup, true);
        var scope = Set.of("integration:amap:read");
        var x = BigDecimal.ONE;
        var y = BigDecimal.TEN;
        actor("SERVICE", scope);
        assertThatThrownBy(() -> enabled.punchAddress(x, y)).isInstanceOf(AuthorizationDeniedException.class);
        clear();
        var sales = UUID.nameUUIDFromBytes("service:rigour-sales-work-service".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        actor("SERVICE", Set.of(), sales);
        assertThatThrownBy(() -> enabled.punchAddress(x, y)).isInstanceOf(AuthorizationDeniedException.class);
        clear();
        actor("SERVICE", scope, sales);
        assertThatThrownBy(() -> enabled.punchAddress(BigDecimal.ZERO, BigDecimal.ZERO))
                .isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(lookup, geocoder);
        when(geocoder.resolveGcj02(x, y)).thenReturn(ReverseGeocoder.GeocodeResult.failed("AMAP_DISABLED"));
        assertThat(controller.punchAddress(x, y).data().status()).isEqualTo("FAILED");
        assertThat(enabled.reverseGcj02(x, y).data().errorCode()).isEqualTo("AMAP_DISABLED");
        verifyNoInteractions(lookup);
        when(lookup.punchAddress(x, y)).thenReturn(new IntakeLocation(
                "RESOLVED", "示例路", "110101", 1d, 10d, "TIANDITU"));
        assertThat(enabled.punchAddress(x, y).data())
                .isEqualTo(new AmapController.PunchAddressResult("RESOLVED", "示例路", "TIANDITU"));
        verify(lookup).punchAddress(x, y);
    }

    @Test void ordinaryUserCannotBypassCustomerScopeThroughProviderEndpoint() throws Exception {
        actor("TENANT", Set.of("integration:amap:read"));
        assertThatThrownBy(() -> controller.around("台球", BigDecimal.ONE, BigDecimal.ONE, 1000, 1, 20))
                .isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(pois, geocoder);
    }

    @Test void onlyExplicitPunchRequestsCanUseTheBackupOnTheExistingSignedRoute() throws Exception {
        actor("SERVICE", Set.of("integration:amap:read"), UUID.nameUUIDFromBytes(
                "service:rigour-sales-work-service".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var mvc = MockMvcBuilders.standaloneSetup(new AmapController(pois, geocoder, lookup, true)).build();
        var route = "/internal/v1/integration/amap/reverse-geocode/gcj02";
        when(geocoder.resolveGcj02(BigDecimal.ONE, BigDecimal.TEN)).thenReturn(ReverseGeocoder.GeocodeResult.failed("AMAP_DISABLED"));
        mvc.perform(get(route).param("longitude", "1").param("latitude", "10")).andExpect(status().isOk());
        verifyNoInteractions(lookup);
        when(lookup.punchAddress(BigDecimal.ONE, BigDecimal.TEN)).thenReturn(
                new IntakeLocation("RESOLVED", "示例路", "110101", 1d, 10d, "TIANDITU"));
        var result = mvc.perform(get(route).param("longitude", "1").param("latitude", "10").param("purpose", "punch"))
                .andExpect(status().isOk()).andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("TIANDITU").doesNotContain("amapLongitude", "amapLatitude");
        verify(geocoder).resolveGcj02(BigDecimal.ONE, BigDecimal.TEN);
        verify(lookup).punchAddress(BigDecimal.ONE, BigDecimal.TEN);
    }

    @Test void serviceWithoutProviderPermissionCannotReverseGeocode() throws Exception {
        actor("SERVICE", Set.of());
        assertThatThrownBy(() -> controller.reverse(BigDecimal.ONE, BigDecimal.ONE))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> controller.reverseGcj02(BigDecimal.ONE, BigDecimal.ONE))
                .isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(pois, geocoder);
    }

    @Test void exhaustedQuotaPreservesUnavailableStatusAndReasonForCrm() throws Exception {
        actor("SERVICE", Set.of("integration:amap:read"));
        when(pois.searchAround("台球", BigDecimal.ONE, BigDecimal.ONE, 1000, 1, 20))
                .thenThrow(new AmapPoiException("AMAP_DAILY_LIMIT", "额度用尽"));
        assertThatThrownBy(() -> controller.around("台球", BigDecimal.ONE, BigDecimal.ONE, 1000, 1, 20))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
                    assertThat(error.getDetails()).singleElement().satisfies(detail -> {
                        assertThat(detail.field()).isEqualTo("amap");
                        assertThat(detail.reason()).isEqualTo("AMAP_DAILY_LIMIT");
                    });
                });
    }

    @Test void signedServiceStillNeedsValidSearchBounds() throws Exception {
        actor("SERVICE", Set.of("integration:amap:read"));
        assertThatThrownBy(() -> controller.around("台球", new BigDecimal("181"), BigDecimal.ONE, 1000, 1, 20))
                .isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(() -> controller.search("台球", "330105", 1, 1000))
                .isInstanceOf(RequestValidationException.class);
        verifyNoInteractions(pois, geocoder);
    }
}
