package com.rigour.analytics;

import com.rigour.analytics.api.controller.RegionalDisplayController;
import com.rigour.analytics.application.service.RegionalDisplayService;
import com.rigour.analytics.application.service.BiDataScopeService;
import com.rigour.analytics.application.service.SupplyDashboardRefreshService;
import com.rigour.analytics.infrastructure.persistence.repository.JdbcRegionalDisplayStore;
import java.sql.Timestamp;
import com.rigour.analytics.application.port.out.*;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.*;
import com.rigour.analytics.application.service.RegionalCoverage;
import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegionalDisplayTest {
    private static final Instant NOW = Instant.parse("2026-12-22T04:00:00Z");
    private static final String DEVICE = "0123456789ABCDEF0123";
    JdbcTemplate db;
    JdbcRegionalDisplayStore store;
    RegionalDisplayService service;
    RegionalSource upstream=mock(RegionalSource.class);
    RegionalCoverage coverage;
    BiDataScopeService scopes=mock(BiDataScopeService.class);
    SupplyDashboardRefreshService refresh=mock(SupplyDashboardRefreshService.class);
    static final UUID TENANT=UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    static final List<String> names=List.of("西安","北京","武汉","杭州","深圳","南京","合肥","上海","成都","苏州","广州");
    static final List<String> codes=List.of("610100","110000","420100","330100","440300","320100","340100","310000","510100","320500","440100");
    Plan plan=new Plan(0,List.of(new Group("一部","0",List.of("610100")),
            new Group("二部","1",List.of("110000","320100","340100")),
            new Group("三部","2",List.of("420100","510100")),
            new Group("四部","3",List.of("330100","320500")),
            new Group("五部","测试员4",List.of("440300","310000","440100"))),Map.of());

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V38__regional_display.sql")).execute(source);
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE bi_etl_checkpoint(tenant_id varchar,source_code varchar,last_success_time timestamp)");
        db.execute("CREATE TABLE bi_sales_order_fact(tenant_id varchar,order_id bigint auto_increment primary key,customer_code varchar,order_date timestamp,region_name varchar,order_status_code varchar,payable_amount decimal(24,6),deleted int)");
        db.execute("CREATE TABLE bi_sales_payment_fact(tenant_id varchar,payment_time timestamp,region_name varchar,paid_amount decimal(24,6),deleted int)");
        store = new JdbcRegionalDisplayStore(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V39__regional_groups.sql")).execute(source);
        db.execute("CREATE TABLE bi_sales_contact_city_dim(tenant_id varchar,department_id bigint,city_name varchar,region_code varchar,department_path varchar)");
        db.execute("CREATE TABLE bi_source_hr_hr_employee(tenant_id varchar,id bigint,employee_code varchar,employee_name varchar,department_id bigint,city_name varchar,employment_status varchar,entry_date timestamp,leave_date timestamp)");
        db.execute("CREATE ALIAS UTC_TIMESTAMP AS 'java.sql.Timestamp utc(int n){return new java.sql.Timestamp(System.currentTimeMillis());}'");
        var clock=Clock.fixed(NOW, ZoneOffset.UTC);
        coverage=new RegionalCoverage(store,upstream,mock(RegionalOrganization.class),clock);
        service=new RegionalDisplayService(store,scopes,refresh,clock,coverage);
        var nodes=new ArrayList<AdminDivisionCatalog.Node>();
        var cities=new HashMap<String,Integer>();
        for(int i=0;i<names.size();i++) {
            db.update("INSERT INTO bi_sales_contact_city_dim VALUES(?,?,?,?,?)",TENANT.toString(),i,names.get(i)+"市","R"+i,i==9?"[3,9]":"["+i+"]");
            db.update("INSERT INTO bi_source_hr_hr_employee VALUES(?,?,?,?,?,NULL,'ACTIVE',NULL,NULL)",TENANT.toString(),i,"E"+i,"测试员"+i,i);
            nodes.add(new AdminDivisionCatalog.Node(codes.get(i),names.get(i)+"市",codes.get(i).endsWith("0000")?"PROVINCE":"PREFECTURE",null,"东北"));
            cities.put(codes.get(i),i==0?1:0);
        }
        when(upstream.catalog(TENANT)).thenReturn(new AdminDivisionCatalog("v1","test","test",nodes));
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(new Counts(coveredSales(),cities,Map.of(0,1,1,0,2,0,3,0,4,0),Map.of(),1,NOW.toEpochMilli(),NOW.toEpochMilli()+10000,null,
                new Stores(Map.of(),cities,Map.of(0,1,1,0,2,0,3,0,4,0),Map.of(),1,0,true)));
        assertThat(coverage.save(TENANT,"admin",plan)).isTrue();
    }

    private Map<String,Integer> coveredSales() {
        var result = new HashMap<String,Integer>();
        for (var staff : store.staff(TENANT.toString())) result.put(staff.id(), 0);
        return result;
    }

    private void ready() {
        db.update("INSERT INTO bi_etl_checkpoint VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','ORDER_SALES_ORDER',?),('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','ORDER_PAYMENT_RECORD',?)",
                Timestamp.from(NOW),Timestamp.from(NOW.minusSeconds(3)));
        db.update("INSERT INTO bi_etl_checkpoint VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','CRM_CUSTOMER',?)",Timestamp.from(NOW));
        store.bind(TENANT.toString(),"admin",DEVICE,"展厅",NOW);
    }

    @Test void dateWindowsAreInclusiveShanghaiDaysAndNeverAcceptFutureOrInvertedDates() {
        ready();
        db.update("INSERT INTO bi_sales_payment_fact VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'西安',11,0)",Timestamp.from(Instant.parse("2024-02-28T16:30:00Z")));
        assertThat(service.read(DEVICE,"month",null,null).from()).hasToString("2026-12-01");
        assertThat(service.read(DEVICE,"quarter",null,null).from()).hasToString("2026-10-01");
        assertThat(service.read(DEVICE,"year",null,null).from()).hasToString("2026-01-01");
        assertThat(service.read(DEVICE,"all",null,null).from()).hasToString("2024-02-29");
        assertThat(service.read(DEVICE,"custom","2026-11-02","2026-11-01").state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"custom","2026-01-01","2026-12-23").state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"custom",null,null).state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"other",null,null).state()).isEqualTo("INVALID");
    }

    @Test void usesWecomAndDistinctOrderingCodesPerPeriod() {
        ready();
        var midnight = Timestamp.from(Instant.parse("2026-11-30T16:00:00Z"));
        db.update("""
                INSERT INTO bi_sales_order_fact(tenant_id,customer_code,order_date,region_name,order_status_code,payable_amount,deleted) VALUES
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',1,?,'南京','COMPLETED',350000,0), ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',1,?,'合肥','SUBMITTED',150000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',3,?,'上海','COMPLETED',1000000,0), ('B',3,?,'北京','COMPLETED',5000000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',4,?,'上海','DRAFT',1000000,0), ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',5,?,'上海','COMPLETED',1000000,1)
                """,midnight,midnight,midnight,midnight,midnight,midnight);
        db.update("""
                INSERT INTO bi_sales_payment_fact VALUES
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'成都',1000,0), ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'苏州',-200,0), ('B',?,'广州',99999,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'广州',88888,0),('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'上海',999,1)
                """,midnight,midnight,midnight,Timestamp.from(midnight.toInstant().plusSeconds(86400)),midnight);
        var view = service.read(DEVICE,"custom","2026-12-01","2026-12-01");
        assertThat(view.state()).isEqualTo("READY");
        assertThat(view.partial()).isFalse();
        assertThat(view.syncedAt()).isEqualTo(NOW.minusSeconds(3));
        for (int i = 0; i < 4; i++) {
            assertThat(view.axisMax()[i]).isZero();
            assertThat(view.axisStep()[i]).isZero();
        }
        assertThat(view.heights()[0]).containsExactly(100,0,0,0,0);
        assertThat(view.heights()[1]).containsExactly(0,100,0,0,100);
        assertThat(view.heights()[2]).containsExactly(0,50,0,0,100);
        assertThat(view.heights()[3]).containsExactly(0,0,100,-20,0);
        assertThat(view.leaders()[1]).containsExactly(1,4);
        assertThat(view.leaders()[3]).containsExactly(2);
        assertThat(view.orderCoverage()).isEqualTo("READY");
        db.execute("UPDATE bi_sales_order_fact SET customer_code='  ' WHERE customer_code='3'");
        var partial=service.read(DEVICE,"month",null,null);
        assertThat(partial.orderCoverage()).isEqualTo("PARTIAL");
        assertThat(partial.leaders()[1]).containsExactly(1);
        assertThat(partial.heights()[2]).containsExactly(view.heights()[2]);
        db.execute("UPDATE bi_sales_order_fact SET customer_code=NULL");
        var waiting=service.read(DEVICE,"month",null,null);
        assertThat(waiting.orderCoverage()).isEqualTo("UNLINKED");
        assertThat(waiting.leaders()[1]).isEmpty();
        assertThat(waiting.heights()[2]).containsExactly(view.heights()[2]);
    }

    @Test void firstValidOrderWithinPeriodChoosesOneGroupAndKeepsEveryAmount() {
        ready();
        String t=TENANT.toString();
        db.update("""
                INSERT INTO bi_sales_order_fact(tenant_id,customer_code,order_date,region_name,order_status_code,payable_amount,deleted)
                VALUES (?, '001', '2026-11-01','西安','SUBMITTED',500,0),
                       (?, '001', '2026-12-01','西安','CANCELLED',500,0),
                       (?, '001', '2026-12-02','北京','SUBMITTED',200,0),
                       (?, ' 001 ', '2026-12-03','上海','COMPLETED',100,0),
                       (?, '1', '2026-12-03','上海','COMPLETED',300,0)
                """,t,t,t,t,t);
        var month=service.read(DEVICE,"month",null,null);
        assertThat(month.heights()[1]).containsExactly(0,100,0,0,100);
        assertThat(month.heights()[2]).containsExactly(0,50,0,0,100);
        assertThat(service.read(DEVICE,"custom","2026-12-03","2026-12-03").heights()[1]).containsExactly(0,0,0,0,100);
        assertThat(service.read(DEVICE,"all",null,null).heights()[1]).containsExactly(100,0,0,0,100);
    }

    @Test void tangshanSharesTheConfiguredGroupWithShijiazhuang() {
        ready();
        var nodes=new ArrayList<>(upstream.catalog(TENANT).nodes());
        nodes.add(new AdminDivisionCatalog.Node("130100","石家庄市","PREFECTURE",null,"华北"));
        nodes.add(new AdminDivisionCatalog.Node("130200","唐山市","PREFECTURE",null,"华北"));
        when(upstream.catalog(TENANT)).thenReturn(new AdminDivisionCatalog("v2","test","test",nodes));
        db.update("INSERT INTO bi_sales_contact_city_dim VALUES(?,20,'石家庄战区','R20','[20]'),(?,21,'唐山市','R21','[21,20]')",TENANT.toString(),TENANT.toString());
        var groups=new ArrayList<>(plan.groups());
        groups.set(1,new Group("北方战区","海龙",List.of("110000","320100","340100","130100","130200")));
        assertThat(coverage.save(TENANT,"admin",new Plan(1,groups,Map.of()))).isTrue();
        db.update("INSERT INTO bi_sales_order_fact(tenant_id,customer_code,order_date,region_name,order_status_code,payable_amount,deleted) VALUES (?, 'H1','2026-12-01','唐山市','COMPLETED',700,0)",TENANT.toString());
        db.update("INSERT INTO bi_sales_payment_fact VALUES (?, '2026-12-01','唐山',600,0)",TENANT.toString());
        var view=service.read(DEVICE,"month",null,null);
        assertThat(view.captions().get(1).cities()).contains("石家庄","唐山");
        assertThat(view.partial()).isFalse();
        for(int i : List.of(1,2,3)) assertThat(view.heights()[i]).containsExactly(0,100,0,0,0);
    }

    @Test void rejectsDuplicateCityAndStaleRevisionAndDoesNotReadManualHistory() {
        ready();
        assertThat(coverage.save(TENANT,"admin",plan)).isFalse();
        var groups=new ArrayList<>(plan.groups());
        groups.set(0,new Group("一部","0",List.of("610100","110000")));
        assertThat(coverage.save(TENANT,"admin",new Plan(1,groups,Map.of()))).isFalse();
        assertThat(store.plan("B").revision()).isZero();
        db.update("INSERT INTO bi_display_contact_daily VALUES(?,CURRENT_DATE,1,3,'杭州',999,'u',CURRENT_TIMESTAMP)",TENANT.toString());
        var view=service.read(DEVICE,"custom","2026-01-01","2026-01-02");
        assertThat(view.heights()[0]).containsExactly(100,0,0,0,0);
        verify(upstream).reach(eq(TENANT),argThat(q->q.start().equals(Instant.parse("2025-12-31T16:00:00Z"))
                && q.endExclusive().equals(Instant.parse("2026-01-02T16:00:00Z"))
                && q.roster().get("9").departments().equals(List.of("9","3"))));
        assertThat(view.captions().get(4).leader()).isEqualTo("测试员4");
        assertThat(view.captions().get(4).cities()).contains("上海");
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(Counts.waiting());
        assertThat(service.read(DEVICE,"month",null,null).observedAt()).isNull();
        db.update("INSERT INTO bi_sales_contact_city_dim VALUES(?,90,'未知城市','R90','[90]')",TENANT.toString());
        assertThat(service.read(DEVICE,"month",null,null).state()).isEqualTo("CONFIGURE");
    }

    @Test void globalReadDoesNotRequireEmployeeOrWriteAndRestrictedAccessStopsBeforeSource() {
        try(var context=mockStatic(AuthorizationContext.class)) {
            var admin=mock(CallerIdentity.class);
            when(admin.tenantId()).thenReturn(TENANT);
            when(admin.userId()).thenReturn(UUID.randomUUID());
            context.when(AuthorizationContext::requireCurrent).thenReturn(admin);
            ready();
            db.update("INSERT INTO bi_sales_order_fact(tenant_id,order_date,region_name,order_status_code,payable_amount,deleted) VALUES (?,?,?, 'SUBMITTED',10,0)",
                    TENANT.toString(), Timestamp.from(NOW), "西安");
            var result = service.report(null,LocalDate.parse("2026-12-22"));
            assertThat(result.counts().national()).isOne();
            assertThat(result.quality().ordersIncomplete()).isTrue();
            assertThat(result.quality().paymentsIncomplete()).isFalse();
            assertThat(result.quality().syncedAt()).isNotNull();
            assertThat(service.report(LocalDate.parse("2026-12-01"),LocalDate.parse("2026-12-21"))
                    .quality().ordersIncomplete()).isFalse();
            verifyNoInteractions(refresh);
            assertThat(service.save(new Plan(1,plan.groups(),Map.of()))).isTrue();
            verify(refresh).requireRefreshAuthority();
            clearInvocations(upstream);
            doThrow(new SecurityException()).when(scopes).requireGlobalGovernance();
            assertThatThrownBy(()->service.report(null,LocalDate.parse("2026-12-22"))).isInstanceOf(SecurityException.class);
            assertThatThrownBy(()->service.save(plan)).isInstanceOf(SecurityException.class);
            verifyNoInteractions(upstream);
        }
    }

    @Test void computesBalancedDesensitizedAxisBoundsForProductionScaleData() {
        ready();
        var day = Timestamp.from(Instant.parse("2026-12-05T02:00:00Z"));
        for (int j=0;j<5;j++) {
        // 销售额：五区分别为 68万、158万、214万、128万、265万 -> 上限应自动取整为 300 万元（步长 100）
        db.update("""
                INSERT INTO bi_sales_order_fact(tenant_id,customer_code,order_date,region_name,order_status_code,payable_amount,deleted) VALUES
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',101,?,'西安','COMPLETED',680000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',102,?,'北京','COMPLETED',1580000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',103,?,'武汉','COMPLETED',2140000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',104,?,'杭州','COMPLETED',1280000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',105,?,'深圳','COMPLETED',2650000,0)
                """, day, day, day, day, day);
        // 回款额：五区最高 224 万 -> 上限应取整为 240 或 250 万元
        db.update("""
                INSERT INTO bi_sales_payment_fact VALUES
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'西安',480000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'北京',1220000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'武汉',1400000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'杭州',2240000,0),
                ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'深圳',1840000,0)
                """, day, day, day, day, day);
        }
        db.execute("UPDATE bi_sales_order_fact SET payable_amount=payable_amount/5");
        db.execute("UPDATE bi_sales_payment_fact SET paid_amount=paid_amount/5");
        var view = service.read(DEVICE, "month", null, null);
        assertThat(view.state()).isEqualTo("READY");
        assertThat(view.axisMax()[2]).isEqualByComparingTo("300");
        assertThat(view.axisStep()[2]).isEqualByComparingTo("100");
        assertThat(view.heights()[2]).containsExactly(23, 53, 71, 43, 88);
        assertThat(view.axisMax()[3]).isEqualByComparingTo("240");
        assertThat(view.axisStep()[3]).isEqualByComparingTo("60");
        assertThat(view.heights()[3]).containsExactly(20, 51, 58, 93, 77);
        db.execute("UPDATE bi_sales_order_fact SET payable_amount=528000 WHERE customer_code='101'");
        var near = service.read(DEVICE, "month", null, null);
        assertThat(near.heights()[2]).containsExactly(88, 53, 71, 43, 88);
        assertThat(near.leaders()[2]).containsExactly(4);
        var all = service.read(DEVICE, "all", null, null);
        assertThat(all.leaders()[2]).containsExactly(4);
        assertThat(all.leaders()[3]).containsExactly(3);
        db.update("INSERT INTO bi_sales_payment_fact VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',?,'未匹配',90000000,0)", day);
        var partial = service.read(DEVICE, "month", null, null);
        assertThat(partial.leaders()[3]).containsExactly(3);
        assertThat(partial.leaders()[2]).containsExactly(4);
    }

    @Test void noBusinessPayloadUntilPairingAndSyncAndNoReuseAfterRevocation() throws Exception {
        var controller = new RegionalDisplayController(service);
        var response = new MockHttpServletResponse();
        var initial = controller.display(null,"month",null,null,"people-v3",response).data();
        assertThat(initial.state()).isEqualTo("PAIRING");
        assertThat(initial.heights()).isNull();
        assertThat(initial.axisMax()).isNull();
        assertThat(initial.axisStep()).isNull();
        var cookie = response.getHeader("Set-Cookie");
        assertThat(cookie).contains("HttpOnly","Secure","SameSite=Strict","Path=/api/v1/analytics/regional-display");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        var value = cookie.split(";")[0].split("=")[1];
        assertThat(store.bind(TENANT.toString(),"admin",initial.code(),"一号屏",NOW)).isTrue();
        assertThat(store.bind("B","admin",initial.code(),"二号屏",NOW)).isFalse();
        assertThat(controller.display(value,"month",null,null,"people-v3",response).data().state()).isEqualTo("WAITING");
        assertThat(controller.display(initial.code(),"month",null,null,"people-v3",response).data().state()).isEqualTo("PAIRING");
        assertThat(store.devices("B")).isEmpty();
        assertThat(store.devices(TENANT.toString()).getFirst().lastSeen()).isEqualTo(NOW);
        ready();
        assertThat(controller.display(value,"month",null,null,"stores-v2",response).data().state()).isEqualTo("WAITING");
        assertThat(controller.display(value,"month",null,null,"people-v3",response).data().state()).isEqualTo("READY");
        assertThat(store.disable("B","admin",initial.code(),NOW)).isFalse();
        assertThat(store.disable(TENANT.toString(),"admin",initial.code(),NOW)).isTrue();
        assertThat(controller.display(value,"month",null,null,"people-v3",response).data().state()).isEqualTo("REVOKED");
        assertThat(store.bind(TENANT.toString(),"admin",initial.code(),"一号屏",NOW)).isFalse();
        assertThat(store.devices(TENANT.toString())).hasSize(1);
        assertThatThrownBy(() -> service.bind(DEVICE,"展厅")).isInstanceOf(RuntimeException.class);
        assertThat(store.devices(TENANT.toString())).hasSize(1);
    }

    @Test void unorderedTreeInheritsNearestCityAndRetainsNonCityTeam() {
        String t=TENANT.toString();
        db.update("UPDATE bi_sales_contact_city_dim SET city_name='西安战区' WHERE department_id=0");
        db.update("INSERT INTO bi_sales_contact_city_dim VALUES(?,12,'西安一队','R12','[0,12]'),(?,13,'大客户组','R13','[0,13,12]')",t,t);
        db.update("INSERT INTO bi_source_hr_hr_employee VALUES(?,12,'E12','甲',12,NULL,'ACTIVE',NULL,NULL),(?,13,'E13','乙',13,NULL,'ACTIVE',NULL,NULL)",t,t);
        assertThat(coverage.save(TENANT,"admin",new Plan(1,plan.groups(),Map.of()))).isTrue();
        var directory=coverage.report(t,null,NOW).directory();
        assertThat(directory.unmatched()).isEmpty();
        assertThat(directory.parentDepartments()).containsKeys("0","12","3").doesNotContainKey("9");
        assertThat(directory.tradingDepartments()).doesNotContain("西安一队","大客户组");
        verify(upstream).reach(eq(TENANT),argThat(q->q.roster().get("13").departments().equals(List.of("13","12","0"))
                && q.roster().get("12").city().equals("610100") && q.roster().get("13").group()==0));
        db.update("UPDATE bi_sales_contact_city_dim SET department_path='[3,9,10]' WHERE department_id=10");
        assertThat(coverage.report(t,null,NOW).directory().parents()).containsEntry("440100","320500");
        db.update("UPDATE bi_sales_contact_city_dim SET city_name='西安/未知' WHERE department_id=12");
        assertThat(coverage.report(t,null,NOW).directory().unmatched()).contains("西安/未知");
    }

    @Test void vacantGroupAndCityOnlyCountAsZeroAfterGrantVerification() {
        ready();
        String t=TENANT.toString();
        db.update("DELETE FROM bi_source_hr_hr_employee WHERE department_id=0");
        var cities=new HashMap<String,Integer>();
        codes.subList(1,codes.size()).forEach(code->cities.put(code,0));
        cities.put("110000",3);
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(new Counts(coveredSales(),cities,
                Map.of(1,3,2,0,3,0,4,0),Map.of(),3,NOW.toEpochMilli(),NOW.toEpochMilli()+1000,null,
                new Stores(Map.of(),cities,Map.of(1,3,2,0,3,0,4,0),Map.of(),3,0,true)));
        var counts=coverage.report(t,null,NOW).counts();
        assertThat(counts.national()).isEqualTo(3);
        assertThat(counts.cities()).containsEntry("610100",0);
        assertThat(counts.departments()).containsEntry("0",0);
        var screen=service.read(DEVICE,"month",null,null);
        assertThat(screen.observedAt()).isEqualTo(NOW);
        assertThat(screen.heights()[0]).containsExactly(0,100,0,0,0);
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(Counts.waiting());
        assertThat(coverage.report(t,null,NOW).counts().cities()).isEmpty();
        assertThat(service.read(DEVICE,"month",null,null).observedAt()).isNull();
    }

    @Test void combinedDepartmentStaysInOneGroupWithoutInventingCity() {
        String t=TENANT.toString();
        db.update("UPDATE bi_sales_contact_city_dim SET city_name='广州/上海',department_path='[4,10]' WHERE department_id=10");
        var report=coverage.report(t,null,NOW);
        assertThat(report.configured()).isTrue();
        assertThat(report.counts().cities()).doesNotContainKeys("440100","310000");
        verify(upstream).reach(eq(TENANT),argThat(q->q.roster().get("10").city().equals("dept:10")
                && q.roster().get("10").departments().contains("4") && q.roster().get("10").group()==4));
        db.update("UPDATE bi_sales_contact_city_dim SET city_name='广州/武汉',department_path='[10]' WHERE department_id=10");
        assertThat(coverage.report(t,null,NOW).configured()).isFalse();
    }

    @Test void oldCrmPeriodCountsCannotBecomeFirstContactCounts() {
        ready();
        var old=new Stores(Map.of(),Map.of(),Map.of(0,1,1,0,2,0,3,0,4,0),Map.of(),1,0,null);
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(new Counts(coveredSales(),Map.of(),
                Map.of(0,1,1,0,2,0,3,0,4,0),Map.of(),1,NOW.toEpochMilli(),NOW.toEpochMilli()+10000,null,old));
        var view=service.read(DEVICE,"month",null,null);
        assertThat(view.peopleCoverage()).isEqualTo("READY");
        assertThat(view.leaders()[0]).containsExactly(0);
        assertThat(coverage.report(TENANT.toString(),null,NOW).counts().stores()).isNull();
    }

    @Test void noSaleCoveredCannotWinEvenWithGroupSummary() {
        ready();
        when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(new Counts(Map.of(),Map.of(),
                Map.of(0,1,1,0,2,0,3,0,4,0),Map.of(),1,NOW.toEpochMilli(),NOW.toEpochMilli()+10000,null,null));
        var screen=service.read(DEVICE,"month",null,null);
        assertThat(screen.peopleCoverage()).isEqualTo("PARTIAL");
        assertThat(screen.leaders()[0]).isEmpty();
    }

    @Test void screenUsesPeopleIndependentlyOfStoreLinks() {
        ready();
        for (int n=0;n<=2;n++) {
            var stores=new Stores(Map.of(),Map.of(),Map.of(0,0,1,n,2,0,3,0,4,0),Map.of(),n,2-n,true);
            when(upstream.reach(eq(TENANT),any(Request.class))).thenReturn(new Counts(coveredSales(),Map.of(),
                    Map.of(0,2,1,0,2,0,3,0,4,0),Map.of(),2,NOW.toEpochMilli(),NOW.toEpochMilli()+10000,null,stores));
            var view=service.read(DEVICE,"month",null,null);
            assertThat(view.peopleCoverage()).isEqualTo("READY");
            assertThat(view.leaders()[0]).containsExactly(0);
            assertThat(view.heights()[0][1]).isZero();
        }
    }

    @Test void testAccountExclusionRequiresMatchingTenantCodeAndName() {
        ready();
        db.update("UPDATE bi_source_hr_hr_employee SET employee_name='测试打卡号' WHERE id=10");
        for (var code : List.of("E10", "E1", "")) {
            var feed = new RegionalSource.Snapshot(TENANT, NOW.getEpochSecond(), List.of(), code);
            when(upstream.snapshot(TENANT)).thenReturn(Optional.of(feed));
            assertThat(service.read(DEVICE,"month",null,null).totalSales()).isEqualTo(code.equals("E10") ? 10 : 11);
        }
        when(upstream.snapshot(TENANT)).thenReturn(Optional.of(new RegionalSource.Snapshot(
                UUID.randomUUID(), NOW.getEpochSecond(), List.of(), "E10")));
        assertThat(service.read(DEVICE,"month",null,null).totalSales()).isEqualTo(11);
    }

    @Test void hrSnapshotDeduplicatesAcrossUsersCitiesAndGroupsAndRejectsForeignStaleOrMovedRows() {
        ready();
        var rows = new ArrayList<RegionalSource.Account>();
        for (int i : List.of(0,1,2,3,4,9)) {
            rows.add(new RegionalSource.Account(""+i,"E"+i,""+i,
                    Map.of("2026-11-30",List.of(99),"2026-12-01",List.of(1,2,i+3))));
        }
        var data = new RegionalSource.Snapshot(TENANT,NOW.getEpochSecond(),rows,null);
        when(upstream.snapshot(TENANT)).thenReturn(Optional.of(data));
        var report=coverage.report(TENANT.toString(),Instant.parse("2026-11-30T16:00:00Z"),NOW);
        assertThat(report.counts().national()).isEqualTo(8);
        assertThat(report.counts().groups()).containsEntry(3,4);
        assertThat(report.counts().departments()).containsEntry("3",4);
        assertThat(report.counts().cities()).containsEntry("320500",3);
        assertThat(report.counts().sales()).containsEntry("9",3).doesNotContainKey("10");
        assertThat(report.counts().stores()).isNull();
        var view=service.read(DEVICE,"month",null,null);
        assertThat(view.peopleCoverage()).isEqualTo("PARTIAL");
        assertThat(view.matchedSales()).isEqualTo(6);
        assertThat(view.totalSales()).isEqualTo(11);
        assertThat(view.leaders()[0]).containsExactly(3);
        assertThat(service.read(DEVICE,"all",null,null).leaders()[0]).containsExactly(3);
        assertThat(view.heights()[0]).containsExactly(75,75,75,100,75);
        for (var invalid : List.of(new RegionalSource.Snapshot(UUID.randomUUID(),data.observed(),rows,null),
                new RegionalSource.Snapshot(TENANT,data.observed()-10800,rows,null),
                new RegionalSource.Snapshot(TENANT,data.observed(),List.of(new RegionalSource.Account("0","E0","1",Map.of())),null))) {
            when(upstream.snapshot(TENANT)).thenReturn(Optional.of(invalid));
            var pending = service.read(DEVICE,"month",null,null);
            assertThat(pending.peopleCoverage()).isEqualTo("WAITING");
            assertThat(pending.leaders()[0]).isEmpty();
        }
        verify(upstream,never()).reach(any(),any());
    }
}
