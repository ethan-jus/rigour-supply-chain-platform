package com.rigour.sales.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rigour.sales.application.service.FieldworkReportService.*;
import com.rigour.sales.application.service.VisitWorkbook;
import com.rigour.shared.export.ExportJobs;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.UUID;

class VisitExportsHttpTest {
    @Test
    void bindsLedgerAndInheritedTaskRoutes() throws Exception {
        var jobs = mock(ExportJobs.class);
        var api = new VisitExports(mock(VisitWorkbook.class));
        ReflectionTestUtils.setField(api, "jobs", jobs);
        var mvc = MockMvcBuilders.standaloneSetup(api).build();
        String root = "/api/v1/sales/management/exports";
        mvc.perform(
                        post(root + "/visits")
                                .param("from", "2026-12-17")
                                .param("to", "2026-12-18")
                                .param("visitType", "FIRST")
                                .param("person", "")
                                .param("city", "无锡")
                                .param("images", "false")
                                .param("map", "true"))
                .andExpect(status().isOk());
        verify(jobs)
                .submit(
                        eq("拜访记录.xlsx"),
                        argThat(
                                filter ->
                                        filter instanceof ExportQuery q
                                                && q.visitType() == VisitType.FIRST
                                                && q.person() == null
                                                && q.map()
                                                && q.from().equals(LocalDate.of(2026, 12, 17))
                                                && "无锡".equals(q.city())),
                        eq(false),
                        any(),
                        any());
        UUID id = UUID.randomUUID();
        mvc.perform(get(root)).andExpect(status().isOk());
        mvc.perform(delete(root + "/" + id)).andExpect(status().isOk());
        mvc.perform(get(root + "/" + id + "/download")).andExpect(status().isOk());
        verify(jobs).list();
        verify(jobs).cancel(id);
        verify(jobs).download(eq(id), any());
    }
}
