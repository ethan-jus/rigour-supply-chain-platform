package com.rigour.merchant.infrastructure.persistence.repository;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

class CrmResponsibilityWriterTest {
    @ParameterizedTest
    @CsvSource({"URC,乌鲁木齐市,URC,乌鲁木齐市", ",,XA,西安市"})
    void verifiedCustomerAreaWinsOverSalespersonsHomeCity(
            String mapped, String sourceName, String expectedCode, String expectedCity) {
        var jdbc = mock(JdbcTemplate.class);
        var employees = mock(CrmEmployeeClient.class);
        byte[] party = new byte[16];
        when(employees.owner("t", "sales")).thenReturn(new CrmEmployeeClient.Owner(
                "sales", "业务员", true, null, 1, 12L, "西安市", List.of(), 1, 1));
        when(jdbc.queryForList(contains("FROM crm_customer WHERE"), eq("t"), eq(party)))
                .thenReturn(List.of(Map.of("id", 1L, "owner_employee_code", "sales", "revision", 1)));
        when(jdbc.queryForList(contains("area_name IN"), eq("t"), eq("西安市"), eq("西安")))
                .thenReturn(List.of(Map.of("area_code", "XA", "area_name", "西安市")));
        when(jdbc.queryForList(contains("area_code=? AND area_name=?"), eq("t"), eq("URC"), eq("乌鲁木齐市")))
                .thenReturn(List.of(Map.of("area_code", "URC", "area_name", "乌鲁木齐市")));
        when(jdbc.queryForList(contains("SELECT parent_area_code"), eq("t"), anyString()))
                .thenReturn(List.of(Collections.singletonMap("parent_area_code", null)));

        new CrmResponsibilityWriter(jdbc, employees).fillMissingRegion("t", party, sourceName, () -> mapped);

        verify(jdbc).update(contains("SET region_code"), eq(expectedCode), eq(expectedCity), eq("t"), eq(1L), eq(1));
    }
}
