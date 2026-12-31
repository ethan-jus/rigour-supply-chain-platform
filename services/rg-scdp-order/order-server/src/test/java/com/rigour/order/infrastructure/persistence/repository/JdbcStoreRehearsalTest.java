package com.rigour.order.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.merchant.api.v1.model.SourceLink.*;

import com.rigour.order.application.port.out.StoreRehearsal.Evidence;
import com.rigour.order.application.service.sales.StoreRehearsalService;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.tenant.iam.client.*;
import java.math.BigDecimal;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;

class JdbcStoreRehearsalTest {
    private static MySQLContainer mysql;
    private static JdbcTemplate db;
    private static TransactionTemplate read;
    private final UUID tenant = UUID.randomUUID();
    private final UUID user = UUID.randomUUID();
    private final Evidence evidence = mock(Evidence.class);
    private final Map<String,Account> accounts = new HashMap<>();

    @BeforeAll static void start() {
        String url = System.getenv("ORDER_REHEARSAL_TEST_URL");
        DriverManagerDataSource ds;
        if (url == null) {
            mysql = new MySQLContainer("mysql:8.4");
            mysql.start();
            ds = new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
        } else {
            if (!url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/order_b1_test"))
                throw new IllegalArgumentException("需要本机隔离预演库");
            ds = new DriverManagerDataSource(url,"root",System.getenv("ORDER_REHEARSAL_TEST_PASSWORD"));
        }
        Flyway.configure().dataSource(ds).locations("classpath:db/bootstrap","classpath:db/migration").load().migrate();
        db = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        read = new TransactionTemplate(manager);
        read.setReadOnly(true);
    }

    @AfterAll static void stop() { if (mysql != null) mysql.stop(); }

    @BeforeEach void data() {
        String t = tenant.toString();
        for (int i=1;i<=11;i++) {
            String status = switch (i) {
                case 1 -> "SUBMITTED";
                case 7 -> "CANCELLED";
                case 8 -> "DRAFT";
                case 9 -> "DELETED";
                default -> "COMPLETED";
            };
            db.update("""
                    INSERT INTO order_sales_order(tenant_id,order_no,customer_id,customer_code_snapshot,region_code,
                        order_status_code,order_date,owner_employee_code,payable_amount,paid_amount,unpaid_amount,deleted)
                    VALUES(?,?,?,?,?,?,?, ?,100,60,40,?)
                    """,t,"N"+i,i==8?null:i,"H"+i,i==11?"OTHER":"XA",status,i==8?null:"2026-01-01 00:00:00",
                    i==1?"SELF":"OTHER",i==10?1:0);
            accounts.put(""+i,new Account(i<=3?"H"+i:"C"+i,i<=3?2:1,
                    List.of(new Interval("123",0,Long.MAX_VALUE,""))));
        }
        db.update("""
                INSERT INTO order_payment_record(tenant_id,order_id,payment_no,payment_time,paid_amount,
                    payment_owner_department_id,payment_owner_code,payment_status_code,payment_owner_evidence)
                SELECT tenant_id,id,CONCAT('P',order_no),NOW(),60,12,'E1','CHECKED','AT_PAYMENT'
                FROM order_sales_order WHERE tenant_id=? AND order_no IN ('N1','N2','N3','N4','N5','N6','N8')
                """,t);
        db.update("""
                INSERT INTO order_sales_shipment(tenant_id,shipment_no,sales_order_id)
                SELECT tenant_id,CONCAT('S',order_no),id FROM order_sales_order WHERE tenant_id=? AND order_no IN ('N1','N7')
                """,t);
        db.update("""
                INSERT INTO order_fund_document(tenant_id,document_no,direction_code,amount,occurred_time)
                VALUES(?,'F01','RECEIPT',100,NOW())
                """,t);
        when(evidence.directory()).thenReturn(new Directory("XA",true,accounts));
        when(evidence.basis(any())).thenAnswer(call -> {
            FactIds ids = call.getArgument(0);
            return new Basis(ids.orders().stream().map(id -> new Fact(id,"ASSIGNMENT",BigDecimal.valueOf(100),
                    id.equals(ids.orders().getFirst())?"SELF":"OTHER")).toList(),
                    ids.payments().stream().map(id -> new Fact(id,"REVIEW",BigDecimal.valueOf(60),"E1")).toList());
        });
    }

    private StoreRehearsalService.Report report(String mode) {
        return scoped(mode, StoreRehearsalService::report);
    }

    private <T> T scoped(String mode, java.util.function.Function<StoreRehearsalService,T> query) {
        var caller = new CallerIdentity("TENANT",user,tenant,user,null,UUID.randomUUID(),1,1,1,Set.of(),
                Set.of(LEDGER,"order:register-payments:read",LIBRARY,SOURCE_READ,"crm:match:read",
                        "order:fund:read","order:refund:read","order:shipment:read"));
        var all = new Limit("ALL",List.of());
        var clause = new Clause(UUID.randomUUID(),"ORDER",mode,all,all,all,false);
        SupplyAuthorizationClient client = (actor,action) -> new SupplyAuthorizationView("ACTIVE",
                tenant,user,"SELF",1,1,1,1,caller.permissions(),action,true,List.of(clause),all,all);
        TestAuthorizationContext.set(caller);
        try (var context = SupplyAuthorizationContext.open(client,caller,client.authorization(caller,LEDGER))) {
            var store = new JdbcStoreRehearsal(db,new OrderDataScope(client,db));
            var service = new StoreRehearsalService(store,evidence);
            return read.execute(tx -> {
                assertThat(db.queryForObject("SELECT @@session.transaction_read_only", Integer.class)).isOne();
                return query.apply(service);
            });
        } finally { TestAuthorizationContext.clear(); }
    }

    @Test void orderDatesAreTenantAndServiceScopedAndKeepEmptyLinks() {
        var service=new StoreRehearsalService(new JdbcStoreRehearsal(db,new OrderDataScope(null,db)),evidence);
        var t=tenant.toString();
        assertThatThrownBy(()->scoped("ALL",StoreRehearsalService::orderDates))
                .isInstanceOf(AuthorizationDeniedException.class);
        String id=UUID.randomUUID().toString();
        db.update("""
                INSERT INTO order_customer_store_link VALUES
                (?,1,?,UUID(),9007199254740995,'门店甲',0,253402300799999,'ACTIVE'),
                (?,7,UUID(),UUID(),2,'门店乙',0,253402300799999,'ACTIVE'),
                (?,1,UUID(),UUID(),3,'其他租户',0,253402300799999,'ACTIVE')
                """,t,id,t,UUID.randomUUID().toString());
        db.update("""
                UPDATE order_sales_order o JOIN order_customer_store_link l
                  ON o.customer_id=l.customer_id AND l.tenant_id=?
                SET o.store_id=l.store_id,o.store_link_id=l.link_id WHERE o.tenant_id=?
                """,t,t);
        var crm=UUID.nameUUIDFromBytes(("service:"+CRM_SERVICE).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.function.BiFunction<UUID,Set<String>,CallerIdentity> identity=(principal,permissions)->
                new CallerIdentity("SERVICE",principal,tenant,null,null,UUID.randomUUID(),0,0,0,Set.of(),permissions);
        try {
            TestAuthorizationContext.set(identity.apply(user,Set.of(DATES_READ)));
            assertThatThrownBy(service::orderDates).isInstanceOf(AuthorizationDeniedException.class);
            TestAuthorizationContext.set(identity.apply(crm,Set.of()));
            assertThatThrownBy(service::orderDates).isInstanceOf(AuthorizationDeniedException.class);
            TestAuthorizationContext.set(identity.apply(crm,Set.of(DATES_READ)));
            var page=service.orderDates();
            assertThat(page.tenantId()).isEqualTo(t);
            var date=java.time.Instant.parse("2026-01-01T00:00:00Z");
            assertThat(page.links()).hasSize(2).contains(new OrderDates(id,"9007199254740995",date,date));
            assertThat(page.links()).filteredOn(r->"2".equals(r.storeId())).singleElement()
                    .satisfies(row->assertThat(row.firstAt()).isNull());
            for (String status:List.of("CANCELLED","DRAFT","DELETED")) {
                db.update("UPDATE order_sales_order SET order_status_code=? WHERE tenant_id=? AND order_no='N1'",status,t);
                assertThat(service.orderDates().links()).allMatch(r->r.firstAt()==null && r.lastAt()==null);
            }
            db.update("UPDATE order_sales_order SET order_status_code='COMPLETED',deleted=1 WHERE tenant_id=? AND order_no='N1'",t);
            assertThat(service.orderDates().links()).allMatch(r->r.lastAt()==null);
        } finally { TestAuthorizationContext.clear(); }
    }

    @Test void exactStoreFilterIgnoresNamesAndKeepsLedgerScopeAndPaging() {
        var t=tenant.toString();
        var id=9007199254740995L;
        db.update("UPDATE order_sales_order SET customer_name_snapshot=? WHERE tenant_id=?",Long.toString(id),t);
        db.update("UPDATE order_sales_order SET store_id=?,store_link_id=UUID() WHERE tenant_id=? AND customer_id IN (1,2,7,10)",id,t);
        var criteria=new com.rigour.order.application.port.out.OrderRegisterStore.OrderCriteria(
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                "orderDate","desc",null,null,null,Set.of(),Map.of(),null,null,null,null,id);
        var ledger=new JdbcOrderRegisterStore(db,new OrderDataScope(null,db));
        assertThat(ledger.orders(t,0,2,criteria).items()).hasSize(2);
        assertThat(ledger.orders(t,2,2,criteria).items()).hasSize(1);
        assertThat(ledger.orders(t,0,20,criteria).items()).extracting(row->row.orderNo())
                .containsExactlyInAnyOrder("N1","N2","N7");
        assertThat(ledger.orders(UUID.randomUUID().toString(),0,20,criteria).items()).isEmpty();
        var restricted=mock(OrderDataScope.class);
        when(restricted.registerPredicate(any())).thenReturn(
                new OrderDataScope.Predicate("o.owner_employee_code=?",List.of("SELF")));
        var allowed=new JdbcOrderRegisterStore(db,restricted).orders(t,0,20,criteria);
        assertThat(allowed.items()).extracting(row->row.orderNo()).containsExactly("N1");
        assertThat(allowed.total()).isOne();
    }

    @Test void exactLinkedHistoryIsCappedToVisibleStoreOrCode() {
        String t=tenant.toString();
        db.update("UPDATE order_sales_order SET store_id=customer_id+100,store_link_id=UUID() WHERE tenant_id=? AND customer_id IN (1,2,10)",t);
        scoped("ALL", service -> {
            assertThat(service.history(null,"101",null)).extracting(History::code).containsExactly("H1");
            assertThat(service.history(null,null,"H2")).extracting(History::customerId).containsExactly("2");
            assertThat(service.history(null,null,"H3")).isEmpty();
            assertThat(service.history(null,null,"H10")).isEmpty();
            assertThatThrownBy(() -> service.history(null,null,null)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> service.history(null,"101","H2")).isInstanceOf(RuntimeException.class);
            return true;
        });
        scoped("SELF", service -> {
            assertThat(service.history(null,"102",null)).isEmpty();
            assertThat(service.history(null,null,"H1")).hasSize(1);
            return true;
        });
    }

    @Test void nationalMappingPreservesTransactionsAndDoesNotEmitCrmFacts() throws Exception {
        String t=tenant.toString(), other=UUID.randomUUID().toString(), link=UUID.randomUUID().toString();
        long id=db.queryForObject("SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no='N1'",Long.class,t);
        String columns="customer_id,customer_code_snapshot,owner_employee_code,region_code,order_status_code,"
                +"payable_amount,paid_amount,unpaid_amount,revision,updated_time,crm_fact_revision";
        String check="SELECT "+columns+" FROM order_sales_order WHERE tenant_id=? AND id=?";
        var before=db.queryForMap(check,t,id);
        db.update("""
                INSERT INTO order_customer_store_link
                VALUES(?,1,?,UUID(),9007199254740995,'新店',0,253402300799999,'ACTIVE'),
                      (?,1,UUID(),UUID(),2,'外企',0,253402300799999,'ACTIVE')
                """,t,link,other);
        var config=new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment(
                "test",new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(),db.getDataSource()));
        var type=com.rigour.order.infrastructure.persistence.mapper.InternalSalesOrderMapper.class;
        config.addMapper(type);
        var factory=new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(config);
        var outbox=new JdbcStoreOrderOutbox(db,new tools.jackson.databind.ObjectMapper(),java.time.Clock.systemUTC());
        try(var session=factory.openSession(true)) {
            var mapper=session.getMapper(type);
            assertThat(mapper.resolveStore(other,id)).isZero();
            assertThat(mapper.resolveStore(t,id)).isOne();
            mapper.resolveStore(t,id);
            outbox.enqueue(t,id);
            outbox.expirePending();
            assertThat(db.queryForMap(check,t,id)).isEqualTo(before);
            var linked=new JdbcOrderRegisterStore(db,mock(OrderDataScope.class)).linkedStores(t,List.of(id));
            assertThat(linked.get(Long.toString(id)).storeId()).isEqualTo("9007199254740995");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM order_crm_result_outbox WHERE tenant_id=?",Integer.class,t)).isZero();
            assertThat(db.queryForObject("SELECT store_link_id FROM order_sales_order WHERE tenant_id=? AND id=?",
                    String.class,t,id)).isEqualTo(link);
            db.update("UPDATE order_sales_order SET customer_id=2 WHERE tenant_id=? AND id=?",t,id);
            mapper.resolveStore(t,id);
            assertThat(db.queryForObject("SELECT store_id FROM order_sales_order WHERE tenant_id=? AND id=?",
                    Long.class,t,id)).isNull();
            db.update("UPDATE order_sales_order SET customer_id=1,store_id=7,ownership_id=8,store_request_id='request',"
                    +"store_submission_status='AUTHORIZED' WHERE tenant_id=? AND id=?",t,id);
            assertThat(mapper.resolveStore(t,id)).isZero();
            outbox.enqueue(t,id);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM order_crm_result_outbox WHERE tenant_id=?",Integer.class,t)).isOne();
        }
    }

    @Test void independentGroupsAndTwoDepartmentBasesInReadOnlyTransaction() {
        var result = report("ALL");
        assertThat(result.buckets()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "COMPLETED",5,"SUBMITTED",1,"CANCELLED",1,"DRAFT",1,"DELETED",1,"SOFT_DELETED",1));
        assertThat(result.payable()).isEqualByComparingTo("600");
        assertThat(result.draftPayments()).isOne();
        assertThat(result.unallocatedFunds()).isOne();
        assertThat(result.orders()).filteredOn(d -> d.multipleSources()).hasSize(3)
                .allMatch(d -> !d.changedCode() && d.storeId()==null);
        assertThat(result.orders()).filteredOn(d -> d.changedCode() && "COMPLETED".equals(d.bucket()))
                .hasSize(3).allMatch(d -> !d.multipleSources() && "123".equals(d.storeId()));
        assertThat(result.orders()).filteredOn(d -> d.shipments()==1).extracting(d -> d.bucket())
                .containsExactlyInAnyOrder("CANCELLED","SUBMITTED");
        assertThat(result.biPayments().get("REVIEW").amount()).isEqualByComparingTo("360");
        assertThat(result.ledgerPayments().get("PAYMENT").count()).isEqualTo(6);
        assertThat(result.biOrders().get("ASSIGNMENT").count()).isEqualTo(6);
        assertThat(result.discrepancies()).isZero();
    }

    @Test void compareNetReceiptsAndDebtPerOrderWithoutRewritingHistory() {
        db.update("""
                INSERT INTO order_refund_record(tenant_id,refund_no,order_id,refund_time,refund_amount,refund_status_code)
                SELECT tenant_id,CONCAT('R',order_no),id,NOW(),10,IF(order_no='N1','CONFIRMED','CANCELLED')
                FROM order_sales_order WHERE tenant_id=? AND order_no IN ('N1','N2')
                """,tenant.toString());
        var data = report("ALL");
        assertThat(data.discrepancies()).isOne();
        var difference = data.orders().stream().filter(o -> o.discrepancy()).findFirst().orElseThrow();
        assertThat(difference.number()).isEqualTo("N1");
        assertThat(difference.paidDelta()).isEqualByComparingTo("10");
        assertThat(difference.unpaidDelta()).isZero();
        assertThat(data.paid()).isEqualByComparingTo("360");
        assertThat(db.queryForObject("SELECT paid_amount FROM order_sales_order WHERE tenant_id=? AND order_no='N1'",
                BigDecimal.class,tenant.toString())).isEqualByComparingTo("60");
    }

    @Test void selfStillNeedsStoreScopeAndIndependentPaymentEvidence() {
        var limited = report("SELF");
        assertThat(limited.orders()).hasSize(1);
        assertThat(limited.orders().getFirst().payments()).isEmpty();
        when(evidence.directory()).thenReturn(new Directory("XA",false,Map.of()));
        assertThat(report("SELF").orders()).isEmpty();
    }
}
