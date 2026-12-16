package com.rigour.merchant.infrastructure.persistence.repository;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

class CrmResponsibilityWriterTest {
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final CrmEmployeeClient employees = mock(CrmEmployeeClient.class);
    final byte[] party = new byte[16];
    final CrmResponsibilityWriter writer = new CrmResponsibilityWriter(jdbc, employees);

    private void customerWithOwner() {
        when(employees.owner("t", "sales")).thenReturn(new CrmEmployeeClient.Owner(
                "sales", "业务员", true, null, 1, 12L, "西安战区", List.of(), 1, 1));
        when(jdbc.queryForList(contains("FROM crm_customer WHERE"), eq("t"), eq(party)))
                .thenReturn(List.of(Map.of("id", 1L, "owner_employee_code", "sales", "revision", 1)));
    }

    @Test
    void takesDisplayNameFromMappedRegionEvenAfterRename() {
        customerWithOwner();
        when(jdbc.queryForList(contains("b.source_object_id=?"), eq("t"), eq("connector"), eq("45576"), eq(party)))
                .thenReturn(List.of(Map.of("area_code", "URC", "area_name", "乌鲁木齐市")));
        when(jdbc.queryForList(contains("SELECT parent_area_code"), eq("t"), eq("URC")))
                .thenReturn(List.of(Collections.singletonMap("parent_area_code", null)));

        writer.fillMissingRegion("t", party, "connector", "45576");

        verify(jdbc).update(contains("SET region_code"), eq("URC"), eq("乌鲁木齐市"), eq("t"), eq(1L), eq(1));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "UNKNOWN"})
    void neverDefaultsToEmployeesCity(String areaId) {
        customerWithOwner();
        when(jdbc.queryForList(contains("area_name IN"), eq("t"), anyString(), anyString()))
                .thenReturn(List.of(Map.of("area_code", "XA", "area_name", "西安市")));
        writer.fillMissingRegion("t", party, "connector", areaId);
        verify(jdbc, never()).update(contains("SET region_code"), any(), any(), any(), any(), any());
    }
}
