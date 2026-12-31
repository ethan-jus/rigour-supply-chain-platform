package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.rigour.merchant.api.v1.model.StoreVisitQueryModels.*;
import com.rigour.sales.api.SalesVisitWorkbenchController;
import com.rigour.sales.api.SalesWorkVisitPlanController;
import com.rigour.sales.api.v1.SalesWorkApi;
import com.rigour.sales.application.port.out.CrmStoreVisitClient;
import com.rigour.sales.application.port.out.SalesWorkAttendanceRepository;
import com.rigour.sales.application.port.out.SalesWorkVisitRepository;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.FieldPolicy;
import com.rigour.sales.application.port.out.SalesWorkQueryRepository.SalesProfile;
import com.rigour.sales.application.port.out.SalesWorkVisitPlanRepository;
import com.rigour.sales.infrastructure.persistence.JdbcSalesWorkVisitPlanRepository;
import com.rigour.sales.infrastructure.persistence.SalesUuidCodec;
import com.rigour.shared.context.*;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class HomeSummaryHttpTest {
    private final UUID tenant = UUID.randomUUID(), user = UUID.randomUUID(), profile = UUID.randomUUID();
    private final LocalDate date = LocalDate.of(2026, 12, 31);
    private final SalesWorkContextService context = mock(SalesWorkContextService.class);
    private final CrmStoreVisitClient crm = mock(CrmStoreVisitClient.class);
    private final Clock clock = Clock.fixed(java.time.Instant.parse("2026-12-30T16:00:00Z"), java.time.ZoneOffset.UTC);
    private final SalesVisitWorkbenchService visits = new SalesVisitWorkbenchService(crm, clock);

    private void authorize(String... permissions) {
        TestAuthorizationContext.set(new CallerIdentity("TENANT", user, tenant, user, null, UUID.randomUUID(),
                1, 1, 1, Set.of(), Set.of(permissions)));
    }

    @AfterEach void clear() { TestAuthorizationContext.clear(); }

    private SalesWorkVisitPlanService plans(SalesWorkVisitPlanRepository repository) {
        return new SalesWorkVisitPlanService(repository, null, context, null, clock, null);
    }

    @Test void invalidHistoryDoesNotReachCrmAndTodayMeansTheBusinessDayInChina() {
        authorize("sales:visit:own:read");
        var bad = com.rigour.shared.core.exception.BusinessException.class;
        assertThatThrownBy(() -> visits.overview(LocalDate.of(2025,12,31), date)).isInstanceOf(bad);
        assertThatThrownBy(() -> visits.overview(date, date.plusDays(1))).isInstanceOf(bad);
        assertThatThrownBy(() -> visits.visits(date, date.minusDays(1), "all","ALL",null,1,20)).isInstanceOf(bad);
        assertThatThrownBy(() -> visits.visits(date, date.plusDays(1), "all","ALL",null,1,20)).isInstanceOf(bad);
        verifyNoInteractions(crm);
        visits.overview(LocalDate.of(2026, 1, 1), date);
        verify(crm).ownVisitOverview(LocalDate.of(2026, 1, 1), date);
    }

    @Test void personalHistoryRoutesRejectOutOfBoundsBeforeReadingAProfileOrLocation() {
        authorize("sales:context:read","sales:track:own:read","sales:visit:own:read","sales:visit-plan:own:read");
        var audit = new SalesFieldworkReviewService(null,null,context,null,null,clock);
        var repo = mock(SalesWorkAttendanceRepository.class);
        var work = new SalesWorkAttendanceService(context,repo,null,null,null,null,null,clock,
                null,null,null,null,null,null);
        var records = new SalesWorkVisitService(context,repo,null,null,null,null,null,null,null,null,null,
                clock,null,null,null);
        var schedule = plans(mock(SalesWorkVisitPlanRepository.class));
        var bad = com.rigour.shared.core.exception.BusinessException.class;
        var old = LocalDate.of(2025,12,31);
        for (var day : List.of(old,date.plusDays(1))) {
            assertThatThrownBy(() -> audit.own(day)).isInstanceOf(bad);
            assertThatThrownBy(() -> work.workDay(day)).isInstanceOf(bad);
            assertThatThrownBy(() -> work.track(day)).isInstanceOf(bad);
            assertThatThrownBy(() -> work.ownPunches(day)).isInstanceOf(bad);
            assertThatThrownBy(() -> records.visits(day,1,20)).isInstanceOf(bad);
            assertThatThrownBy(() -> work.attendanceMonth(day.toString().substring(0,7))).isInstanceOf(bad);
        }
        assertThatThrownBy(() -> schedule.ownPlans(old)).isInstanceOf(bad);
        assertThatThrownBy(() -> schedule.ownPlanSummary(old)).isInstanceOf(bad);
        verifyNoInteractions(repo,context);
    }

    @Test void undatedAndDatedVisitsHaveMatchingCountBoundsAndAppointmentsAllowTomorrow() {
        authorize("sales:visit:own:read","sales:visit-plan:own:read");
        when(context.resolveIdentity(any(),any())).thenReturn(new SalesWorkContextService.SalesIdentity(
                null,new SalesProfile(profile,UUID.randomUUID(),"E1",null,"ACTIVE")));
        var repo=mock(SalesWorkVisitRepository.class);
        var records=new SalesWorkVisitService(context,null,repo,null,null,null,null,null,null,null,null,
                clock,null,null,null);
        var start=LocalDate.of(2026,1,1);
        records.visits(2,20);
        verify(repo).findVisits(tenant,profile,start,date,20,20);
        verify(repo).countVisits(tenant,profile,start,date);
        records.visits(start,1,20);
        verify(repo).findVisits(tenant,profile,start,start,20,0);
        verify(repo).countVisits(tenant,profile,start,start);
        var appointments=mock(SalesWorkVisitPlanRepository.class);
        plans(appointments).ownPlans(date.plusDays(1));
        verify(appointments).findOwnPlans(tenant,profile,date.plusDays(1));
    }

    @Test void currentMonthAttendanceKeepsCalendarDaysButDoesNotReadFutureFacts() {
        authorize("sales:context:read");
        var appClock=Clock.fixed(java.time.Instant.parse("2026-12-14T16:00:00Z"),java.time.ZoneOffset.UTC);
        var repo=mock(SalesWorkAttendanceRepository.class);
        var work=new SalesWorkAttendanceService(context,repo,null,null,null,null,null,appClock,
                null,null,null,null,null,null);
        var policy=mock(FieldPolicy.class);
        when(policy.timezoneId()).thenReturn("Asia/Shanghai");
        when(policy.businessDayCutoff()).thenReturn(java.time.LocalTime.MIDNIGHT);
        when(context.resolveIdentity(any(),any())).thenReturn(new SalesWorkContextService.SalesIdentity(
                null,new SalesProfile(profile,UUID.randomUUID(),"E1",null,"ACTIVE")));
        when(context.resolvePolicy(eq(tenant),any(),any())).thenReturn(policy);
        work.attendanceMonth("2026-12");
        verify(repo).findWorkDays(tenant,profile,date.withDayOfMonth(1),date.withDayOfMonth(15));
    }

    @Test void distinctReadPermissionsAreCheckedBeforeResolvingOrFetchingAnything() {
        var repository = mock(SalesWorkVisitPlanRepository.class);
        authorize("sales:visit:own:read");
        assertThatThrownBy(() -> plans(repository).ownPlanSummary(date)).isInstanceOf(AuthorizationDeniedException.class);
        authorize("sales:visit-plan:own:read");
        assertThatThrownBy(() -> visits.overview(date, date)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(context, repository, crm);
    }

    @Test void summaryUsesOnlyOwnOpenPlansForThatDateAndDoesNotRequireSnapshotOrVisitJoins() throws Exception {
        authorize("sales:visit-plan:own:read");
        when(context.resolveIdentity(any(), any())).thenReturn(new SalesWorkContextService.SalesIdentity(
                null, new SalesProfile(profile, UUID.randomUUID(), "E1", null, "ACTIVE")));
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true)) {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                    CREATE TABLE sales_visit_plan (tenant_id BINARY(16), sales_profile_id BINARY(16),
                         planned_date DATE, status VARCHAR(24), action_code VARCHAR(50))
                    """);
            insert(jdbc, tenant, profile, date, "PLANNED", null);
            insert(jdbc, tenant, profile, date, "IN_PROGRESS", "VISIT");
            insert(jdbc, tenant, profile, date, "PLANNED", "PROPOSAL");
            insert(jdbc, tenant, profile, date, "COMPLETED", "VISIT");
            insert(jdbc, tenant, profile, date, "CANCELLED", "VISIT");
            insert(jdbc, tenant, profile, date.minusDays(1), "PLANNED", "VISIT");
            insert(jdbc, tenant, UUID.randomUUID(), date, "PLANNED", "VISIT");
            insert(jdbc, UUID.randomUUID(), profile, date, "PLANNED", "VISIT");
            var mvc = MockMvcBuilders.standaloneSetup(new SalesWorkVisitPlanController(
                    plans(new JdbcSalesWorkVisitPlanRepository(jdbc)))).build();
            mvc.perform(get(SalesWorkApi.VISIT_PLANS_PATH).param("date", date.toString()).param("summaryOnly", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.pendingCount").value(3))
                    .andExpect(jsonPath("$.data.pendingVisitCount").value(2))
                    .andExpect(jsonPath("$.data.items").doesNotExist());
            mvc.perform(get(SalesWorkApi.VISIT_PLANS_PATH).param("date", "2027-01-01").param("summaryOnly", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.pendingCount").value(0))
                    .andExpect(jsonPath("$.data.pendingVisitCount").value(0));
        }
    }

    private void insert(JdbcTemplate jdbc, UUID tenant, UUID profile, LocalDate day, String status, String action) {
        jdbc.update("INSERT INTO sales_visit_plan VALUES (?,?,?,?,?)", SalesUuidCodec.encode(tenant),
                SalesUuidCodec.encode(profile), java.sql.Date.valueOf(day), status, action);
    }

    @Test void homeAndLegacyListRequestsKeepSeparateResponses() throws Exception {
        authorize("sales:visit:own:read", "sales:visit-plan:own:read");
        var repository = mock(SalesWorkVisitPlanRepository.class);
        when(context.resolveIdentity(any(), any())).thenReturn(new SalesWorkContextService.SalesIdentity(
                null, new SalesProfile(profile, UUID.randomUUID(), "E1", null, "ACTIVE")));
        var summary = new Summary(3, 1, 2);
        when(crm.ownVisitOverview(date, date)).thenReturn(new Overview(summary));
        when(crm.ownVisits(date, date, "all", "ALL", null, 1, 20)).thenReturn(new Page(List.of(), 4, summary, null));
        var visit = new Row("21", "11", "capture", "示例店", "示例地址", "APPEALED",
                java.time.Instant.parse("2026-12-15T03:00:00Z"), java.time.Instant.parse("2026-12-15T03:15:00Z"),
                "RECORDING_TOO_SHORT", "COMMUNICATED");
        when(crm.ownVisits(date, date, "all", "RESULT_COMMUNICATED", null, 1, 20))
                .thenReturn(new Page(List.of(visit), 1, summary, null));
        var mvc = MockMvcBuilders.standaloneSetup(new SalesVisitWorkbenchController(visits),
                new SalesWorkVisitPlanController(plans(repository))).build();
        var path = "/api/v1/sales/me/visit-workbench";
        mvc.perform(get(path).param("from", date.toString()).param("to", date.toString()).param("summaryOnly","true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.summary.totalVisitCount").value(3))
                .andExpect(jsonPath("$.data.items").doesNotExist()).andExpect(jsonPath("$.data.active").doesNotExist());
        mvc.perform(get(path).param("from", date.toString()).param("to", date.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(4));
        mvc.perform(get(path).param("from", date.toString()).param("to", date.toString()).param("status","RESULT_COMMUNICATED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].visitResult").value("COMMUNICATED"))
                .andExpect(jsonPath("$.data.items[0].status").value("APPEALED"))
                .andExpect(jsonPath("$.data.items[0].reviewReason").value("RECORDING_TOO_SHORT"));
        mvc.perform(get(SalesWorkApi.VISIT_PLANS_PATH).param("date", date.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isArray());
        verify(repository).findOwnPlans(tenant, profile, date);
        verifyNoMoreInteractions(repository);
    }
}
