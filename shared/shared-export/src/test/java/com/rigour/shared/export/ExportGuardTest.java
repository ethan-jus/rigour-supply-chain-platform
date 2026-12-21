package com.rigour.shared.export;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;

class ExportGuardTest {
    @Test
    void saturationAndDisablementDoNotBlockBusinessOrStatus() throws Exception {
        var env = new MockEnvironment();
        var guard = new ExportWebConfiguration.Guard(env);
        var response = new MockHttpServletResponse();
        guard.doFilter(
                new MockHttpServletRequest("GET", "/orders/export"),
                response,
                (req, res) -> {
                    for (String route :
                            new String[] {
                                "/orders/export-selected",
                                "/sales/export.csv",
                                "/sales/export.xlsx",
                                "/payroll/report-export",
                                "/cost-dashboard/exports/1/download"
                            }) {
                        var busy = new MockHttpServletResponse();
                        guard.doFilter(
                                new MockHttpServletRequest("POST", route), busy, (r, s) -> fail());
                        assertEquals(429, busy.getStatus());
                    }
                    env.setProperty("rigour.export.enabled", "false");
                    for (String route :
                            new String[] {
                                "/orders",
                                "/sales/visits",
                                "/cost-dashboard/exports/1",
                                "/sales/management/exports"
                            }) {
                        var online = new MockHttpServletResponse();
                        guard.doFilter(
                                new MockHttpServletRequest("GET", route),
                                online,
                                (r, s) -> online.setStatus(204));
                        assertEquals(204, online.getStatus());
                    }
                });
        assertEquals(200, response.getStatus());
        guard.doFilter(
                new MockHttpServletRequest("GET", "/orders/export"), response, (r, s) -> fail());
        assertEquals(429, response.getStatus());
    }
}
