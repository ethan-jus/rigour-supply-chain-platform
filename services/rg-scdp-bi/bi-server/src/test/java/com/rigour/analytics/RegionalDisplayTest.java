package com.rigour.analytics;

import com.rigour.analytics.api.controller.RegionalDisplayController;
import com.rigour.analytics.application.service.RegionalDisplayService;
import com.rigour.analytics.application.service.BiDataScopeService;
import com.rigour.analytics.application.service.SupplyDashboardRefreshService;
import com.rigour.analytics.infrastructure.persistence.repository.JdbcRegionalDisplayStore;
import java.sql.Timestamp;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.Submission;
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

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V38__regional_display.sql")).execute(source);
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE bi_etl_checkpoint(tenant_id varchar,source_code varchar,last_success_time timestamp)");
        db.execute("CREATE TABLE bi_sales_order_fact(tenant_id varchar,customer_id bigint,order_date timestamp,region_name varchar,order_status_code varchar,payable_amount decimal(24,6),deleted int)");
        db.execute("CREATE TABLE bi_sales_payment_fact(tenant_id varchar,payment_time timestamp,region_name varchar,paid_amount decimal(24,6),deleted int)");
        db.execute("CREATE TABLE bi_customer_dim(tenant_id varchar,customer_id bigint,deleted int)");
        store = new JdbcRegionalDisplayStore(source);
        service = new RegionalDisplayService(store, mock(BiDataScopeService.class),
                mock(SupplyDashboardRefreshService.class), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void ready() {
        db.update("INSERT INTO bi_etl_checkpoint VALUES ('A','ORDER_SALES_ORDER',?),('A','ORDER_PAYMENT_RECORD',?)",
                Timestamp.from(NOW),Timestamp.from(NOW.minusSeconds(3)));
        db.update("INSERT INTO bi_etl_checkpoint VALUES ('A','CRM_CUSTOMER',?)",Timestamp.from(NOW));
        store.bind("A","admin",DEVICE,"展厅",NOW);
    }

    @Test void dateWindowsAreInclusiveShanghaiDaysAndNeverAcceptFutureOrInvertedDates() {
        ready();
        db.update("INSERT INTO bi_sales_payment_fact VALUES ('A',?,'西安',11,0)",Timestamp.from(Instant.parse("2024-02-28T16:30:00Z")));
        assertThat(service.read(DEVICE,"month",null,null).from()).hasToString("2026-12-01");
        assertThat(service.read(DEVICE,"quarter",null,null).from()).hasToString("2026-10-01");
        assertThat(service.read(DEVICE,"year",null,null).from()).hasToString("2026-01-01");
        assertThat(service.read(DEVICE,"all",null,null).from()).hasToString("2024-02-29");
        assertThat(service.read(DEVICE,"custom","2026-11-02","2026-11-01").state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"custom","2026-01-01","2026-12-23").state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"custom",null,null).state()).isEqualTo("INVALID");
        assertThat(service.read(DEVICE,"other",null,null).state()).isEqualTo("INVALID");
    }

    @Test void usesManualReportsAndDistinctOrderingCustomerFilesPerArea() {
        ready();
        var midnight = Timestamp.from(Instant.parse("2026-11-30T16:00:00Z"));
        store.save("A","admin",new Submission(LocalDate.parse("2026-12-01"),0,
                Map.of("西安",1,"北京",0,"武汉",0,"杭州",0,"深圳",0)),NOW);
        db.update("""
                INSERT INTO bi_sales_order_fact VALUES
                ('A',1,?,'南京','COMPLETED',350000,0), ('A',1,?,'合肥','SUBMITTED',150000,0),
                ('A',3,?,'上海','COMPLETED',1000000,0), ('B',3,?,'北京','COMPLETED',5000000,0),
                ('A',4,?,'上海','DRAFT',1000000,0), ('A',5,?,'上海','COMPLETED',1000000,1)
                """,midnight,midnight,midnight,midnight,midnight,midnight);
        db.execute("INSERT INTO bi_customer_dim VALUES ('A',1,0),('A',3,0),('B',3,0)");
        db.update("""
                INSERT INTO bi_sales_payment_fact VALUES
                ('A',?,'成都',1000,0), ('A',?,'苏州',-200,0), ('B',?,'广州',99999,0),
                ('A',?,'广州',88888,0),('A',?,'上海',999,1)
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
        db.execute("DELETE FROM bi_customer_dim WHERE tenant_id='A' AND customer_id=3");
        assertThat(service.read(DEVICE,"month",null,null).partial()).isTrue();
    }

    @Test void dailyReportsReplaceOldVersionsAreTenantScopedAndKeepExplicitZeros() {
        ready();
        var day = LocalDate.parse("2026-12-02");
        var entry = new Submission(day,0,Map.of("西安",42,"兰州",0));
        assertThat(store.save("A","admin",entry,NOW)).isTrue();
        assertThat(store.save("A","admin",entry,NOW)).isFalse();
        assertThat(store.save("A","admin",new Submission(day,1,Map.of("外区",2)),NOW)).isFalse();
        assertThat(store.daily("A",day).cities().get(1).count()).isNull();
        assertThat(store.daily("A",day).cities().get(2).count()).isZero();
        assertThat(store.daily("B",day).revision()).isZero();
        assertThat(store.save("B","admin",entry,NOW)).isTrue();
        assertThat(store.save("A","admin",new Submission(day,1,Map.of("西安",20,"乌鲁木齐",5,"广州",50)),NOW)).isTrue();
        assertThat(store.save("A","admin",new Submission(day.plusDays(1),0,Map.of("兰州",25)),NOW)).isTrue();
        var month=service.read(DEVICE,"month",null,null);
        assertThat(month.heights()[0]).containsExactly(100,0,0,0,100);
        assertThat(month.lastReport()).isEqualTo(day.plusDays(1));
        assertThat(month.leaders()[0]).isEmpty();
        assertThat(service.read(DEVICE,"custom","2026-12-02","2026-12-02").heights()[0])
                .containsExactly(50,0,0,0,100);
        assertThat(service.read(DEVICE,"all",null,null).from()).isEqualTo(day);
        assertThatThrownBy(() -> service.save(entry)).isInstanceOf(RuntimeException.class);
        try (var context=mockStatic(AuthorizationContext.class)) {
            UUID id=UUID.randomUUID();
            context.when(AuthorizationContext::requireCurrent).thenReturn(
                new CallerIdentity("TENANT",id,UUID.randomUUID(),id,null,id,1,1,1,Set.of(),Set.of()));
            assertThat(service.save(new Submission(day,0,Map.of("广州",-1)))).isFalse();
            assertThat(service.save(new Submission(day.plusMonths(1),0,Map.of("广州",1)))).isFalse();
            assertThat(service.save(entry)).isTrue();
            assertThat(service.daily(day).revision()).isOne();
        }
    }

    @Test void computesBalancedDesensitizedAxisBoundsForProductionScaleData() {
        ready();
        var day = Timestamp.from(Instant.parse("2026-12-05T02:00:00Z"));
        for (int j=0;j<5;j++) {
        // 销售额：五区分别为 68万、158万、214万、128万、265万 -> 上限应自动取整为 300 万元（步长 100）
        db.update("""
                INSERT INTO bi_sales_order_fact VALUES
                ('A',101,?,'西安','COMPLETED',680000,0),
                ('A',102,?,'北京','COMPLETED',1580000,0),
                ('A',103,?,'武汉','COMPLETED',2140000,0),
                ('A',104,?,'杭州','COMPLETED',1280000,0),
                ('A',105,?,'深圳','COMPLETED',2650000,0)
                """, day, day, day, day, day);
        // 回款额：五区最高 224 万 -> 上限应取整为 240 或 250 万元
        db.update("""
                INSERT INTO bi_sales_payment_fact VALUES
                ('A',?,'西安',480000,0),
                ('A',?,'北京',1220000,0),
                ('A',?,'武汉',1400000,0),
                ('A',?,'杭州',2240000,0),
                ('A',?,'深圳',1840000,0)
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
        db.execute("UPDATE bi_sales_order_fact SET payable_amount=528000 WHERE customer_id=101");
        var near = service.read(DEVICE, "month", null, null);
        assertThat(near.heights()[2]).containsExactly(88, 53, 71, 43, 88);
        assertThat(near.leaders()[2]).containsExactly(4);
        var all = service.read(DEVICE, "all", null, null);
        for (int[] leaders : all.leaders()) assertThat(leaders).isEmpty();
        db.update("INSERT INTO bi_sales_payment_fact VALUES ('A',?,'未匹配',1000,0)", day);
        var partial = service.read(DEVICE, "month", null, null);
        assertThat(partial.leaders()[3]).isEmpty();
        assertThat(partial.leaders()[2]).containsExactly(4);
    }

    @Test void noBusinessPayloadUntilPairingAndSyncAndNoReuseAfterRevocation() throws Exception {
        var controller = new RegionalDisplayController(service);
        var response = new MockHttpServletResponse();
        var initial = controller.display(null,"month",null,null,response).data();
        assertThat(initial.state()).isEqualTo("PAIRING");
        assertThat(initial.heights()).isNull();
        assertThat(initial.axisMax()).isNull();
        assertThat(initial.axisStep()).isNull();
        var cookie = response.getHeader("Set-Cookie");
        assertThat(cookie).contains("HttpOnly","Secure","SameSite=Strict","Path=/api/v1/analytics/regional-display");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        var value = cookie.split(";")[0].split("=")[1];
        assertThat(store.bind("A","admin",initial.code(),"一号屏",NOW)).isTrue();
        assertThat(store.bind("B","admin",initial.code(),"二号屏",NOW)).isFalse();
        assertThat(controller.display(value,"month",null,null,response).data().state()).isEqualTo("WAITING");
        assertThat(controller.display(initial.code(),"month",null,null,response).data().state()).isEqualTo("PAIRING");
        assertThat(store.devices("B")).isEmpty();
        assertThat(store.devices("A").getFirst().lastSeen()).isEqualTo(NOW);
        assertThat(store.disable("B","admin",initial.code(),NOW)).isFalse();
        assertThat(store.disable("A","admin",initial.code(),NOW)).isTrue();
        assertThat(controller.display(value,"month",null,null,response).data().state()).isEqualTo("REVOKED");
        assertThat(store.bind("A","admin",initial.code(),"一号屏",NOW)).isFalse();
        assertThat(store.devices("A")).isEmpty();
        assertThatThrownBy(() -> service.bind(DEVICE,"展厅")).isInstanceOf(RuntimeException.class);
        assertThat(store.devices("A")).isEmpty();
    }
}
