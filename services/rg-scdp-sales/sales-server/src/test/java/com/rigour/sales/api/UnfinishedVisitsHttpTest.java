package com.rigour.sales.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.UnfinishedVisitView;
import com.rigour.sales.application.service.SalesWorkAttendanceService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class UnfinishedVisitsHttpTest {
    @Test
    void listsOwnWorkDayAsAnArrayAndKeepsCrmIdsAsStrings() throws Exception {
        var service = mock(SalesWorkAttendanceService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new SalesWorkAttendanceController(service, new ObjectMapper())).build();
        UUID day = UUID.randomUUID(), capture = UUID.randomUUID();
        var start = Instant.parse("2026-12-30T06:00:00Z");
        when(service.unfinishedVisits(day)).thenReturn(List.of(new UnfinishedVisitView(capture, "9007199254740993",
                "100", "门店", start, start.plusSeconds(60), "CHECKED_OUT", false)));
        mvc.perform(get("/api/v1/sales/work-days/{workDayId}/unfinished-visits", day))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data[0].captureId").value(capture.toString()))
                .andExpect(jsonPath("$.data[0].visitId").isString())
                .andExpect(jsonPath("$.data[0].visitId").value("9007199254740993"))
                .andExpect(jsonPath("$.data[0].storeId").value("100"))
                .andExpect(jsonPath("$.data[0].checkedInAt").value(start.toString()))
                .andExpect(jsonPath("$.data[0].checkedOutAt").value(start.plusSeconds(60).toString()))
                .andExpect(jsonPath("$.data[0].status").value("CHECKED_OUT"))
                .andExpect(jsonPath("$.data[0].resultSubmitted").value(false));
    }
}
