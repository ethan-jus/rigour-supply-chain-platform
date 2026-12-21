package com.rigour.sales.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.hr.api.v1.model.HrFieldworkOrganization;
import com.rigour.merchant.api.v1.model.FieldworkSources;
import com.rigour.sales.api.v1.model.FieldworkReport.*;
import com.rigour.sales.application.port.out.*;
import com.rigour.sales.application.port.out.FieldworkFacts.*;
import com.rigour.shared.context.*;

import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

class FieldworkReportServiceTest {
    final LocalDate day = LocalDate.of(2026, 11, 20);
    final Instant now = Instant.parse("2026-11-20T09:40:00Z");
    final UUID tenant = UUID.randomUUID(),
            a = UUID.randomUUID(),
            b = UUID.randomUUID(),
            plan = UUID.randomUUID();
    final FieldworkFacts facts = mock(FieldworkFacts.class);
    final FieldworkDirectory directory = mock(FieldworkDirectory.class);
    final SalesManagementScope scope = mock(SalesManagementScope.class);
    final SalesManagementDirectory.Access access =
            new SalesManagementDirectory.Access(false, Set.of("A", "B"));
    final FieldworkReportService service =
            new FieldworkReportService(facts, directory, scope, Clock.fixed(now, ZoneOffset.UTC));

    void bind(Set<String> actions) throws Exception {
        var m = AuthorizationContext.class.getDeclaredMethod("set", CallerIdentity.class);
        m.setAccessible(true);
        var user = UUID.randomUUID();
        m.invoke(
                null,
                new CallerIdentity(
                        "TENANT",
                        user,
                        tenant,
                        user,
                        null,
                        UUID.randomUUID(),
                        1,
                        1,
                        1,
                        Set.of(),
                        actions));
    }

    @AfterEach
    void clear() throws Exception {
        var m = AuthorizationContext.class.getDeclaredMethod("clear");
        m.setAccessible(true);
        m.invoke(null);
    }

    Instant at(String t) {
        return LocalDateTime.parse("2026-11-20T" + t)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toInstant();
    }

    StaffPunch punch(UUID p, String type, String t) {
        return new StaffPunch(p, new Punch(type, at(t), at(t), UUID.randomUUID()));
    }

    VisitFact visit(
            UUID owner,
            String code,
            int seq,
            String store,
            UUID linked,
            int files,
            int verified,
            long ms) {
        return new VisitFact(
                new Visit(
                        UUID.randomUUID(),
                        owner,
                        day,
                        code,
                        code,
                        store,
                        null,
                        "CHECKED_OUT",
                        at("10:00"),
                        at("10:12"),
                        "完成",
                        null,
                        null,
                        linked,
                        seq,
                        "VALID",
                        null,
                        "v7",
                        10,
                        1,
                        files,
                        verified,
                        ms,
                        null,
                        null,
                        null,
                        at("10:13"), true, ms, null, null, null, null),
                store,
                null, null);
    }

    @BeforeEach
    void seed() throws Exception {
        bind(Set.of("sales:dashboard:read", "sales:fieldwork:read", "sales:visit-record:read"));
        when(scope.resolve(any(), eq("sales:fieldwork:read"))).thenReturn(access);
        when(scope.resolve(any(), eq("sales:visit-record:read"))).thenReturn(access);
        when(scope.resolve(any(), eq("sales:dashboard:read"))).thenReturn(access);
        when(facts.roster(tenant, day, access))
                .thenReturn(
                        List.of(
                                new Profile(
                                        a,
                                        "A",
                                        "销售甲",
                                        "101",
                                        UUID.randomUUID(),
                                        "FINISHED",
                                        now.plusSeconds(3600),
                                        5800,
                                        1,
                                        false, now.minusSeconds(100)),
                                new Profile(
                                        b,
                                        "B",
                                        "销售乙",
                                        "102",
                                        UUID.randomUUID(),
                                        "ACTIVE",
                                        now.minusSeconds(1),
                                        null,
                                        null,
                                        true, now)));
        when(directory.organization(eq(tenant), any(), anyList()))
                .thenReturn(
                        List.of(
                                new HrFieldworkOrganization(
                                        "A", "甲", "杭州", 1L, "北组", Map.of(1L, "北组", 9L, "总部")),
                                new HrFieldworkOrganization(
                                        "B", "乙", "杭州", 2L, "南组", Map.of(2L, "南组", 9L, "总部"))));
        when(directory.salesDepartments(tenant)).thenReturn(List.of(
                new HrFieldworkOrganization.Department("2", "1", "南组"),
                new HrFieldworkOrganization.Department("1", "9", "北组"),
                new HrFieldworkOrganization.Department("8", "9", "其他区域")));
        when(facts.punches(tenant, day, access))
                .thenReturn(
                        List.of(
                                punch(a, "CHECK_IN", "08:45"),
                                punch(a, "CHECK_OUT", "12:10"),
                                punch(a, "CHECK_IN", "13:05"),
                                punch(a, "CHECK_OUT", "17:25"),
                                punch(b, "CHECK_IN", "09:00")));
        when(facts.plans(tenant, day, access))
                .thenReturn(List.of(new StaffPlan(a, plan), new StaffPlan(a, UUID.randomUUID())));
        when(facts.visits(tenant, day, day, access, null))
                .thenReturn(
                        List.of(
                                visit(a, "A", 1, "same", plan, 2, 1, 123000),
                                visit(a, "A", 2, "same", plan, 1, 1, 30000),
                                visit(b, "B", 1, "same", null, 0, 0, 0)));
        var contact = new FieldworkSources.Contact("shared", at("10:10"));
        when(directory.sources(eq(tenant), any()))
                .thenReturn(
                        new FieldworkSources.Result(
                                Map.of(
                                        "101",
                                                new FieldworkSources.Contacts(
                                                        "READY", now, List.of(contact)),
                                        "102",
                                                new FieldworkSources.Contacts(
                                                        "READY", now, List.of(contact))),
                                Map.of()));
    }

    private VisitFact locatedVisit(int minute, String store, Double latitude, boolean ongoing) {
        var at = at("10:00").plusSeconds(minute * 60L);
        return new VisitFact(new Visit(UUID.randomUUID(), a, day, "A", "销售甲", store, null,
                ongoing ? "CHECKED_IN" : "CHECKED_OUT", at, ongoing ? null : at.plusSeconds(120),
                null, null, null, null, minute, ongoing ? "IN_PROGRESS" : "VALID", null, null,
                10, 1, 0, 0, 0, null, null, null, at, true, 0L, null, null, null, null), store, null, null,
                java.math.BigDecimal.valueOf(116), latitude == null ? null : java.math.BigDecimal.valueOf(latitude));
    }

    @Test void teamRosterUsesHrMembershipAndRequiresBothIdentityKeys() {
        when(directory.salesMembers(tenant, now)).thenReturn(List.of(
                new HrFieldworkOrganization.Member("101","A","甲","业务员"),
                new HrFieldworkOrganization.Member("201","B","乙","业务员"),
                new HrFieldworkOrganization.Member("202","OUT","其他团队","业务员")));
        var report = service.report(day, rosterFilter("person",true,1,null,null,null),false,true);
        assertThat(report.rosterMembers()).extracting(RosterMember::code).containsExactly("A","B");
        assertThat(report.rosterMembers().get(0).profileId()).isEqualTo(a);
        assertThat(report.rosterMembers().get(1).profileId()).isNull();
        assertThat(report.items()).extracting(Employee::salesProfileId).containsExactly(a);
    }

    private FieldworkReportService.Filters rosterFilter(String sort, boolean ascending, int page,
            String from, String to, FieldworkReportService.VisitResult result) {
        return new FieldworkReportService.Filters(null, null, false, null, null, false, sort, page, 1,
                null, ascending, from == null ? null : LocalTime.parse(from),
                to == null ? null : LocalTime.parse(to), result);
    }

    @Test void rosterUsesFirstCheckInAndIncludesBothBoundaryMinutes() {
        when(facts.punches(tenant, day, access)).thenReturn(List.of(punch(a, "CHECK_IN", "08:45:59"),
                punch(a, "CHECK_OUT", "12:00"), punch(a, "CHECK_IN", "13:00")));
        var result = service.report(day, rosterFilter("checkIn", false, 1, "08:45", "08:45", null));
        assertThat(result.items()).extracting(Employee::salesProfileId).containsExactly(a);
        assertThat(result.summary().people()).isEqualTo(1);
        assertThat(service.report(day, rosterFilter("checkIn", false, 1, "13:00", null, null)).total()).isZero();
        for (boolean ascending : List.of(false, true)) {
            assertThat(service.report(day, rosterFilter("checkIn", ascending, 2, null, null, null)).items())
                    .extracting(Employee::salesProfileId).containsExactly(b);
        }
        assertThatThrownBy(() -> service.report(day, rosterFilter("checkIn", false, 1, "10:00", "09:00", null)))
                .hasMessageContaining("签到开始时间");
    }

    @Test void rosterSeparatesNoVisitFromUnassessedAndFiltersBeforePaging() {
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(locatedVisit(1, "same", null, true)));
        for (var result : FieldworkReportService.VisitResult.values()) {
            var report = service.report(day, rosterFilter("visitCount", false, 1, null, null, result));
            var expected = switch (result) {
                case NONE -> List.of(b);
                case NO_EFFECTIVE -> List.of(a);
                case EFFECTIVE -> List.<UUID>of();
            };
            assertThat(report.items()).extracting(Employee::salesProfileId).containsExactlyElementsOf(expected);
            assertThat(report.total()).isEqualTo(expected.size());
        }
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(
                locatedVisit(1, "one", null, true), locatedVisit(2, "two", null, false)));
        assertThat(service.report(day, rosterFilter("visitCount", false, 1, null, "08:45",
                FieldworkReportService.VisitResult.EFFECTIVE)).items()).extracting(Employee::salesProfileId)
                .containsExactly(a);
        for (var key : List.of("checkIn", "visitCount", "storeCount", "effectiveVisits")) {
            for (var ascending : List.of(false, true)) {
                var first = key.equals("checkIn") == ascending ? a : b;
                assertThat(service.report(day, rosterFilter(key, ascending, 1, null, null, null)).items())
                        .extracting(Employee::salesProfileId).containsExactly(first);
                assertThat(service.report(day, rosterFilter(key, ascending, 2, null, null, null)).items())
                        .extracting(Employee::salesProfileId).containsExactly(first.equals(a) ? b : a);
            }
        }
    }

    @Test void rosterSortsBeforePaginationAndKeepsUnavailableMileageLast() {
        for (String key : List.of("created", "person", "department", "stay", "track", "storeDistance")) {
            for (boolean ascending : List.of(true, false)) {
                var filters = new FieldworkReportService.Filters(null, null, false, null, null, false,
                        key, 1, 1, null, ascending);
                UUID first = switch (key) {
                    case "created", "storeDistance" -> b;
                    case "track" -> a;
                    case "stay" -> ascending ? b : a;
                    default -> ascending ? a : b;
                };
                assertThat(service.report(day, filters).items().getFirst().salesProfileId())
                        .as("%s ascending=%s", key, ascending).isEqualTo(first);
            }
        }
    }

    @Test void rosterSeparatesVisitsDistinctStoresEffectiveAndOrderedStoreDistance() {
        var first = locatedVisit(0, "A店", 40.0, false);
        var second = locatedVisit(10, "B店", 40.001, false);
        var third = locatedVisit(20, "A店", 40.0, false);
        var ongoing = locatedVisit(30, "C店", 40.002, true);
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(ongoing, third, first, second));
        var report = service.report(day, new FieldworkReportService.Filters(null, null, false, a, null, false, null, 1, 20));
        var person = report.items().getFirst();
        assertThat(person.visits()).hasSize(4);
        assertThat(person.storeCount()).isEqualTo(3);
        assertThat(person.effectiveVisits()).isEqualTo(3);
        assertThat(person.storeDistanceMeters()).isEqualTo(444);
        assertThat(person.staySeconds()).isEqualTo(360);
        assertThat(person.distanceMeters()).isEqualTo(5800);
        assertThat(report.summary().stores()).isEqualTo(3);
    }

    @Test void missingMiddleStoreDoesNotBecomeAShortcutAndLessThanTwoVisitsHasNoStoreLeg() {
        var filters = new FieldworkReportService.Filters(null, null, false, a, null, false, null, 1, 20);
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(
                locatedVisit(0, "A店", 40.0, false), locatedVisit(10, "B店", null, false), locatedVisit(20, "C店", 40.002, true)));
        assertThat(service.report(day, filters).items().getFirst().storeDistanceMeters()).isNull();
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(locatedVisit(0, "A店", null, true)));
        assertThat(service.report(day, filters).items().getFirst().storeDistanceMeters()).isZero();
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of());
        assertThat(service.report(day, filters).items().getFirst().storeDistanceMeters()).isZero();
    }

    @Test
    void eachPageRequiresItsOwnMenuBeforeReadingData() throws Exception {
        var filters = new FieldworkReportService.Filters(null, null, false, null, null, false, null, 1, 10);
        bind(Set.of("sales:visit-record:read", "sales:dashboard:read"));
        assertThatThrownBy(() -> service.report(day, filters)).isInstanceOf(AuthorizationDeniedException.class);
        bind(Set.of("sales:fieldwork:read", "sales:dashboard:read"));
        assertThatThrownBy(() -> service.ledger(day, day, null, null, null, false, null, null,
                null, null, null, 1, 10)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.visitContent(a)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(facts);
    }

    @Test
    void fullScopeDeduplicatesAcrossPagesAndRetainsPartialCoverage() {
        var filters =
                new FieldworkReportService.Filters(
                        "杭州", "9", true, null, null, false, "visits", 1, 1);
        var report = service.report(day, filters);
        assertThat(report.total()).isEqualTo(2);
        assertThat(report.items()).hasSize(1);
        var s = report.summary();
        assertThat(s.signedInPeople()).isEqualTo(2);
        assertThat(s.visitingPeople()).isZero();
        assertThat(
                        List.of(
                                s.stores(),
                                s.visits(),
                                s.punches(),
                                s.planned(),
                                s.completedPlans(),
                                s.files(),
                                s.verifiedFiles(),
                                s.contacts(),
                                s.withContacts(),
                                s.withDistance(),
                                s.missingCheckout()))
                .containsExactly(1, 3, 5, 2, 1, 3, 2, 1, 2, 1, 1);
        assertThat(s.verifiedMillis()).isEqualTo(153000);
        assertThat(s.workMinutes()).isEqualTo(465);
        assertThat(report.items().getFirst().periods()).hasSize(2);
        assertThat(report.departments()).containsExactly(
                new DepartmentOption("2", "南组", "1"), new DepartmentOption("1", "北组", null));
        assertThat(
                        service.report(
                                        day,
                                        new FieldworkReportService.Filters(
                                                "杭州", "1", false, null, null, false, "risk", 1, 20))
                                .total())
                .isOne();
        assertThat(
                        service.ledger(
                                        day, day, null, "杭州", "1", false, "same", "VALID", null,
                                        null, null, 1, 1)
                                .total())
                .isEqualTo(2);
    }

    @Test
    void ledgerUsesTheOriginalVisitAndScopeAcrossPlanAndEmployeeFilters() {
        var all =
                service.ledger(day, day, null, null, null, false, "", "", null, null, null, 1, 25);
        var validPage =
                service.ledger(day, day, null, null, null, false, "", "VALID", null, null, null, 1, 1);
        assertThat(validPage.items()).hasSize(1);
        assertThat(validPage.assessmentCounts()).isEqualTo(all.assessmentCounts());
        assertThat(validPage.assessmentCounts().values().stream().mapToInt(Integer::intValue).sum())
                .isEqualTo(all.total());
        var v = all.items().stream().filter(i -> i.planId() != null).findFirst().orElseThrow();
        var exact =
                service.ledger(
                        day, day, a, null, null, false, "", "", "PLANNED", v.id(), "A", 1, 25);
        assertThat(exact.items()).singleElement().isEqualTo(v);
        assertThat(v.city()).isEqualTo("杭州");
        assertThat(v.departmentName()).isEqualTo("北组");
        assertThat(v.receivedAt()).isEqualTo(at("10:13"));
        var byNumber = service.ledger(day, day, a, null, null, false, v.id().toString(), "",
                null, null, null, 1, 25);
        assertThat(byNumber.items()).isEmpty();
        assertThat(all.items().stream().filter(row -> row.profileId().equals(a)).map(Visit::sequence))
                .containsExactly(1, 2);
        assertThat(exact.cities()).containsExactly("杭州");
        assertThat(exact.departments()).containsExactly(
                new DepartmentOption("2", "南组", "1"), new DepartmentOption("1", "北组", null));
        assertThat(
                        service.ledger(
                                        day,
                                        day,
                                        b,
                                        null,
                                        null,
                                        false,
                                        "",
                                        "",
                                        "UNPLANNED",
                                        null,
                                        null,
                                        1,
                                        25)
                                .total())
                .isOne();
        assertThat(
                        service.ledger(
                                        day, day, b, null, null, false, "", "", null, v.id(), null,
                                        1, 25)
                                .items())
                .isEmpty();
    }

    @Test
    void missingAndUnavailableAreUnknownAndDashboardPermissionIsRequired() throws Exception {
        when(directory.sources(any(), any()))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("test"));
        var result =
                service.report(
                        day,
                        new FieldworkReportService.Filters(
                                null, null, false, null, null, false, "risk", 1, 20));
        assertThat(result.summary().withContacts()).isZero();
        assertThat(result.items()).allMatch(r -> r.newContacts() == null && r.issues().isEmpty());
        bind(Set.of());
        assertThatThrownBy(
                        () ->
                                service.report(
                                        day,
                                        new FieldworkReportService.Filters(
                                                null, null, false, null, null, false, "risk", 1,
                                                20)))
                .isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test void httpContractsExposeTheScopedReportAndSupportOldLedgerFields() throws Exception {
        var http=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new com.rigour.sales.api.FieldworkReportController(service)).build();
        var overviewPulse = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/sales/management/fieldwork/report")
                .param("date", day.toString()).param("employeeCode", "B").param("size", "1");
        http.perform(overviewPulse)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.summary.people").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].employeeCode").value("B"));
        var report=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/sales/management/fieldwork/report")
                .param("date",day.toString()).param("departmentId","1").param("size","1");
        http.perform(report).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.total").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.summary.workMinutes").value(465));
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/sales/management/visits/records")
                .param("from",day.toString()).param("to",day.toString()).param("person",b.toString()).param("origin","UNPLANNED"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.total").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].employee").value("B"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].sequence").value(1));
    }
    @Test void emptyDatesReturnAuthorizedHistoryAndStoreSearchOnlyMatchesDisplayedStore() throws Exception {
        var oldDay = day.minusYears(2);
        var old = visit(b, "B", 1, "历史门店", null, 0, 0, 0);
        var raw = old.visit();
        var historical = new Visit(raw.id(), b, oldDay, "B", "B", raw.store(), null, raw.status(),
                raw.arrived().minus(Duration.ofDays(730)), raw.departed().minus(Duration.ofDays(730)),
                null, null, null, null, 1, "VALID", null, null, null, 0, 0, 0, 0, null, null, null, null, false, null, null, null, null, null);
        when(facts.visits(tenant, null, null, access, null)).thenReturn(List.of(
                new VisitFact(historical, old.storeKey(), null, null), visit(a, "A", 1, "本月门店", null, 0, 0, 0)));
        var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.rigour.sales.api.FieldworkReportController(service)).build();
        var get = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/sales/management/visits/records");
        http.perform(get).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].store").value("本月门店"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[1].store").value("历史门店"));
        assertThat(service.ledger(null, null, null, null, null, false, "历史", "VALID",
                null, null, null, 1, 25).items()).extracting(Visit::id).containsExactly(raw.id());
        assertThat(service.ledger(null, null, null, null, null, false, "乙", "",
                null, null, null, 1, 25).items()).isEmpty();
    }

    @Test void visitingPeopleCountsEmployeesWithOpenVisitsAcrossTheWholeRoster() {
        var first = spy(visit(b, "B", 1, "门店一", null, 0, 0, 0).visit());
        var second = spy(visit(b, "B", 2, "门店二", null, 0, 0, 0).visit());
        doReturn(null).when(first).departed();
        doReturn(null).when(second).departed();
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(
                new VisitFact(first, null, null, 1L), new VisitFact(second, null, null, 2L)));
        for (int page : List.of(1, 2)) {
            var report = service.report(day, new FieldworkReportService.Filters(
                    null, null, false, null, null, false, "visits", page, 1));
            assertThat(report.items()).hasSize(1);
            assertThat(report.summary().visitingPeople()).isOne();
            assertThat(report.summary().signedInPeople()).isEqualTo(2);
        }
    }

    @Test void includeDescendantsAddsChildStaffAndTheirVisitsOnBothPages() {
        when(directory.organization(eq(tenant), any(), anyList())).thenReturn(List.of(
                new HrFieldworkOrganization("A", "甲", "西安", 12L, "西安战区", Map.of(12L, "西安战区")),
                new HrFieldworkOrganization("B", "乙", "乌鲁木齐", 41L, "乌鲁木齐市",
                        Map.of(12L, "西安战区", 41L, "乌鲁木齐市"))));
        for (boolean include : List.of(false, true)) {
            var roster = service.report(day, new FieldworkReportService.Filters(
                    null, "12", include, null, null, false, "created", 1, 20));
            var ledger = service.ledger(day, day, null, null, "12", include, "", "", null, null, null, 1, 20);
            assertThat(roster.total()).isEqualTo(include ? 2 : 1);
            assertThat(ledger.items().stream().anyMatch(v -> b.equals(v.profileId()))).isEqualTo(include);
        }
    }

    @Test void departmentChoicesFollowAuthorizedTreeEvenWithNoActivity() {
        for (boolean descendants : List.of(false, true)) {
            var restricted = new SalesManagementDirectory.Access(false, Set.of(), Map.of("1", descendants));
            when(scope.resolve(any(), eq("sales:fieldwork:read"))).thenReturn(restricted);
            when(scope.resolve(any(), eq("sales:visit-record:read"))).thenReturn(restricted);
            var roster = service.report(day, new FieldworkReportService.Filters(null, "1", true, null, null, false, "risk", 1, 20));
            var ledger = service.ledger(day, day, null, null, "1", true, "", "", null, null, null, 1, 20);
            var expected = descendants ? List.of("2", "1") : List.of("1");
            assertThat(roster.departments()).extracting(DepartmentOption::id).isEqualTo(expected);
            assertThat(ledger.departments()).isEqualTo(roster.departments());
            assertThat(roster.total()).isZero();
            assertThat(ledger.total()).isZero();
        }
    }

    @Test void exportIntersectsGrantsOnceAndBatchesTheFrozenResult() throws Exception {
        bind(Set.of("sales:visit-record:read", "sales:visit-record:export"));
        var limited = new SalesManagementDirectory.Access(false, Set.of("A"));
        when(scope.resolve(any(), eq("sales:visit-record:export"))).thenReturn(limited);
        var input = java.util.stream.IntStream.rangeClosed(1, 201)
                .mapToObj(n -> visit(a, "A", n, "门店" + n, null, 0, 0, 0)).toList();
        when(facts.exportVisits(tenant, day, day, limited, null)).thenReturn(input);
        var sink = mock(FieldworkReportService.LedgerSink.class);
        var query = new FieldworkReportService.ExportQuery(day,day,null,null,null,false,null,null,null,null,
                null,"date",false,null,false,false,false);
        service.export(query, sink);
        verify(sink).start(201);
        verify(sink).batch(argThat(list -> list.size()==200),anyMap(),anyMap(),anyMap());
        verify(sink).batch(argThat(list -> list.size()==1),anyMap(),anyMap(),anyMap());
        verify(facts).exportVisits(tenant, day, day, limited, null);
        verify(facts,never()).visits(any(),any(),any(),any(),any());
        bind(Set.of("sales:visit-record:read"));
        assertThatThrownBy(() -> service.export(query, sink)).isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test void ledgerFiltersPersonalVisitHistoryBeforeCountingAndPaging() {
        var first = visit(a, "A", 1, "同一门店", null, 0, 0, 0);
        var again = visit(a, "A", 2, "同一门店", null, 0, 0, 0);
        var unknown = visit(b, "B", 1, "无门店关联", null, 0, 0, 0);
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(first, again, unknown));
        when(facts.storeVisitCounts(eq(tenant), eq(access), anyList())).thenReturn(Map.of(
                first.visit().id(), new StoreVisitCounts(4, 1), again.visit().id(), new StoreVisitCounts(5, 2)));
        for (var type : FieldworkReportService.VisitType.values()) {
            var page = service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                    1, 1, "date", false, type);
            assertThat(page.total()).isOne();
            assertThat(page.items()).extracting(Visit::id).containsExactly(
                    type == FieldworkReportService.VisitType.FIRST ? first.visit().id() : again.visit().id());
        }
    }

    @Test void ledgerSortsWholeResultBeforePagingAndUsesChineseNameOrder() {
        var first = service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                1, 1, "person", null);
        var second = service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                3, 1, "person", null);
        assertThat(first.items()).extracting(Visit::name).containsExactly("甲");
        assertThat(second.items()).extracting(Visit::name).containsExactly("乙");

        Visit beijing = sortVisit(day, "10:00", null, "北京市");
        Visit anshan = sortVisit(day, "09:00", "11:00", "鞍山市");
        Visit suzhou = sortVisit(day.minusDays(1), "12:00", "12:30", "苏州市");
        var rows = List.of(anshan, suzhou, beijing);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("department", null)).toList())
                .containsExactly(anshan, beijing, suzhou);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("date", false)).toList())
                .containsExactly(beijing, anshan, suzhou);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("date", true)).toList())
                .containsExactly(suzhou, beijing, anshan);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("arrived", null)).toList())
                .containsExactly(suzhou, beijing, anshan);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("departed", null)).toList())
                .containsExactly(suzhou, anshan, beijing);
        assertThat(rows.stream().sorted(FieldworkReportService.ledgerOrder("departed", true)).toList())
                .containsExactly(anshan, suzhou, beijing);
    }

    @Test void storeSortKeepsRenamedVisitsTogetherAndSeparatesStoresWithTheSameNameAcrossPages() {
        var newest = visit(a, "A", 1, "北京店", null, 0, 0, 0).visit();
        var old = spy(visit(b, "B", 1, "旧名店", null, 0, 0, 0).visit());
        doReturn(at("09:00")).when(old).arrived();
        var sameName = visit(b, "B", 2, "北京店", null, 0, 0, 0).visit();
        var anshan = visit(a, "A", 2, "鞍山店", null, 0, 0, 0).visit();
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(
                new VisitFact(old, null, null, 1L), new VisitFact(sameName, null, null, 2L),
                new VisitFact(anshan, null, null, 3L), new VisitFact(newest, null, null, 1L)));
        assertThat(service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                1, 2, "store", null).items()).extracting(Visit::id).containsExactly(anshan.id(), newest.id());
        assertThat(service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                2, 2, "store", null).items()).extracting(Visit::id).containsExactly(old.id(), sameName.id());
        assertThat(service.ledger(day, day, null, null, null, false, "", "", null, null, null,
                1, 20, "store", false).items()).extracting(Visit::id)
                .containsExactly(newest.id(), old.id(), sameName.id(), anshan.id());
    }

    @Test void ledgerResolvesOnlyStoresOnThePageByIdEvenWhenNamesMatch() {
        var first = visit(a, "A", 1, "同名门店", null, 0, 0, 0).visit();
        var second = visit(b, "B", 2, "同名门店", null, 0, 0, 0).visit();
        when(facts.visits(tenant, day, day, access, null)).thenReturn(List.of(
                new VisitFact(first, null, null, 11L), new VisitFact(second, null, null, 22L)));
        when(directory.storeRegions(tenant, List.of(11L))).thenReturn(Map.of(11L, "甘肃省庆阳市"));
        var ledger = service.ledger(day, day, a, null, null, false, "", "", null, null, null,
                1, 1, "date", false);
        assertThat(ledger.storeRegions()).containsExactlyEntriesOf(Map.of(first.id(), "甘肃省庆阳市"));
        verify(directory).storeRegions(tenant, List.of(11L));
    }

    private Visit sortVisit(LocalDate businessDay, String arrived, String departed, String department) {
        Visit visit = mock(Visit.class);
        when(visit.date()).thenReturn(businessDay);
        when(visit.arrived()).thenReturn(at(arrived));
        when(visit.departed()).thenReturn(departed == null ? null : at(departed));
        when(visit.departmentName()).thenReturn(department);
        return visit;
    }

    @Test void voiceReviewRequiresRiskScopeAndUsesOnlySoleAutomaticFailures() throws Exception {
        assertThatThrownBy(() -> service.ledger(day,day,null,null,null,false,null,"VOICE_ONLY",null,null,null,1,20))
                .isInstanceOf(AuthorizationDeniedException.class);
        bind(Set.of("sales:visit-record:read","sales:risk:read"));
        var risk = new SalesManagementDirectory.Access(false,Set.of("A"));
        when(scope.resolve(any(),eq("sales:risk:read"))).thenReturn(risk);
        var base = visit(a,"A",1,"门店",null,1,1,600000);
        var raw = spy(base.visit());
        when(raw.voiceActivity()).thenReturn(new com.rigour.sales.api.v1.model.RecordingVoiceActivity(
                600000,300000,30,List.of()));
        when(facts.visits(tenant,day,day,risk,null)).thenReturn(List.of(
                new VisitFact(raw,"S1",10L,null),new VisitFact(base.visit(),"S2",11L,null)));
        when(directory.sources(eq(tenant),any())).thenReturn(new FieldworkSources.Result(Map.of(),Map.of(
                10L,new FieldworkSources.Visit("COMMUNICATED","NO_SPEECH_LIMIT_EXCEEDED","v9",2,null,true,false),
                11L,new FieldworkSources.Visit("COMMUNICATED","DWELL_TOO_SHORT,NO_SPEECH_LIMIT_EXCEEDED","v9",2))));
        var ledger = service.ledger(day,day,null,null,null,false,null,"VOICE_ONLY",null,null,null,1,20);
        assertThat(ledger.total()).isOne();
        assertThat(ledger.voiceSimulation()).isEqualTo(new VoiceSimulation(1,1,0,0));
    }

    @Test void riskQueueIntersectsItsOwnEmployeeScopeWithDashboardScope() throws Exception {
        var f=new FieldworkReportService.Filters(null,null,false,null,null,true,"risk",1,20);
        assertThatThrownBy(()->service.report(day,f,true)).isInstanceOf(AuthorizationDeniedException.class);
        bind(Set.of("sales:fieldwork:read","sales:risk:read"));
        when(scope.resolve(any(),eq("sales:risk:read"))).thenReturn(new SalesManagementDirectory.Access(false,Set.of("A")));
        when(facts.issues(tenant,day,access)).thenReturn(List.of(new StaffIssue(a,new Issue(UUID.randomUUID(),null,"GAP","轨迹缺口","OPEN")),
                new StaffIssue(b,new Issue(UUID.randomUUID(),null,"GAP","范围外","OPEN"))));
        var r=service.report(day,f,true);
        assertThat(r.items()).singleElement().satisfies(row->{assertThat(row.salesProfileId()).isEqualTo(a);assertThat(row.issues()).hasSize(1);});
        assertThat(r.summary().pendingPeople()).isOne();
        assertThat(r.people()).hasSize(1);
    }
}
