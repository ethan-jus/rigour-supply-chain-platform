package com.rigour.order.api.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rigour.shared.export.ExportJobs;
import com.rigour.tenant.iam.client.SupplyAuthorizationClient;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

class RegisterExportsHttpTest {
    @Test
    void jsonRequestsKeepProductArraysAndOrderFilters() throws Exception {
        var jobs = mock(ExportJobs.class);
        var api =
                new RegisterExports(
                        mock(OrderRegisterController.class), mock(SupplyAuthorizationClient.class));
        ReflectionTestUtils.setField(api, "jobs", jobs);
        var mvc = MockMvcBuilders.standaloneSetup(api).build();
        String root = "/api/v1/orders/register/exports/";
        mvc.perform(
                        post(root + "orders")
                                .contentType("application/json")
                                .content(
                                        """
                                        {"dhbLinked":false,"orderDateFrom":"2026-12-17T00:00:00Z"}
                                        """))
                .andExpect(status().isOk());
        verify(jobs)
                .submit(
                        anyString(),
                        argThat(
                                filter ->
                                        filter instanceof RegisterExports.OrdersFilter q
                                                && Boolean.FALSE.equals(q.dhbLinked())
                                                && q.orderDateFrom() != null),
                        eq(false),
                        any(),
                        any());
        for (String path : List.of("lines", "payments")) {
            mvc.perform(
                            post(root + path)
                                    .contentType("application/json")
                                    .content(
                                            """
{"productIds":[1,"2"],"productVariantIds":["3",4],"sortDirection":"desc"}
"""))
                    .andExpect(status().isOk());
        }
        verify(jobs)
                .submit(
                        anyString(),
                        argThat(
                                filter ->
                                        filter instanceof RegisterExports.LinesFilter q
                                                && q.productIds().equals(List.of(1L, 2L))),
                        eq(false),
                        any(),
                        any());
        verify(jobs)
                .submit(
                        anyString(),
                        argThat(
                                filter ->
                                        filter instanceof RegisterExports.PaymentsFilter q
                                                && q.productVariantIds().equals(List.of(3L, 4L))),
                        eq(false),
                        any(),
                        any());
    }
}
