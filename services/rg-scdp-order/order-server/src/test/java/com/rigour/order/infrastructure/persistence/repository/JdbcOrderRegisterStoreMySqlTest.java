package com.rigour.order.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.rigour.order.api.v1.model.OrderRegisterModels.HistoryCoverage;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterLineView;
import com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPage;
import com.rigour.order.application.port.out.OrderRegisterStore.LineCriteria;
import com.rigour.order.application.port.out.OrderRegisterStore.OrderCriteria;
import com.rigour.order.application.port.out.OrderRegisterStore.PaymentCriteria;
import com.rigour.order.infrastructure.persistence.mapper.OrderCostSourceMapper;
import com.rigour.shared.context.TestAuthorizationContext;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 期间统计/未回款/创建人 SQL 在真实 MySQL 上验证：分组合计口径、期末未回款含往期订单、
 * 快照优先于订单字段、历史覆盖状态与四项应收合计。
 */
@Testcontainers
class JdbcOrderRegisterStoreMySqlTest {
    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_order")
                    .withUsername("rigour_order")
                    .withPassword("rigour_order");

    static final String TENANT = UUID.randomUUID().toString();
    static final String TENANT_COVERED = UUID.randomUUID().toString();
    static JdbcTemplate jdbc;
    static JdbcOrderRegisterStore store;

    @BeforeAll
    static void migrate() {
        // 与运行时一致：DATETIME 按 UTC 会话读写，否则测试写库与读库的时区约定会互相偏移。
        String url =
                MYSQL.getJdbcUrl()
                        + (MYSQL.getJdbcUrl().contains("?") ? "&" : "?")
                        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        var ds = new DriverManagerDataSource(url, MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration", "classpath:db/bootstrap")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(ds);
        // 无授权上下文时 OrderDataScope 返回 1=1，本测试只验证 SQL 口径本身。
        TestAuthorizationContext.clear();
        store = new JdbcOrderRegisterStore(jdbc, new OrderDataScope(null, jdbc));
        fixture();
    }

    @Test
    void settlementDateFiltersWholeOrdersAndAllReceiptsWithoutMultiplyingShares() {
        var tenant = UUID.randomUUID().toString();
        var from = Instant.parse("2026-11-30T16:00:00Z");
        var until = Instant.parse("2026-12-31T16:00:00Z");
        String cash = "2026-08-19T02:40:54Z";
        for (String no : List.of("IN", "END", "PENDING")) {
            long id = order(tenant, no, 1, "C", "门店", "沪", "EMP", "销售", cash, 117, 0);
            insertPayment(tenant, no + "-1", id, cash, 100, "CHECKED", null);
            insertPayment(tenant, no + "-2", id, cash, 17, no.equals("PENDING") ? "RECEIVED" : "CHECKED", null);
            jdbc.update("UPDATE order_sales_order SET order_status_code='COMPLETED',payment_status_code='PAID',"
                    + "paid_amount=117,settlement_not_before=?,settlement_reduction_amount=741 WHERE id=?",
                    Timestamp.from(no.equals("END") ? until : from), id);
        }
        var orders = store.orders(tenant, 0, 20, new OrderCriteria(
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                null,null,null,null,Map.of(),null,from,until,"ADJUSTMENT", null));
        assertThat(orders.total()).isOne();
        assertThat(orders.totals().get("payableAmount")).isEqualByComparingTo("117");
        var order = orders.items().getFirst();
        assertThat(order.orderNo()).isEqualTo("IN");
        assertThat(order.paymentTime()).isEqualTo(Instant.parse(cash));
        assertThat(order.settlement().settledAt()).isEqualTo(from);
        assertThat(order.settlement().method()).isEqualTo("其他调整结清");
        assertThat(order.settlement().methodCode()).isEqualTo("ADJUSTMENT");
        assertThat(store.payments(tenant, 0, 20, new PaymentCriteria(
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                null,null,null,null,Map.of(),null,null,"RECEIPT")).total()).isZero();
        assertThat(order.settlement().performanceMonth()).isEqualTo("2026-12");
        var payments = store.payments(tenant, 0, 20, new PaymentCriteria(
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                null,null,null,null,Map.of(),from,until,"ADJUSTMENT"));
        assertThat(payments.total()).isEqualTo(2);
        assertThat(payments.items()).hasSize(2).allSatisfy(row -> {
            assertThat(row.settlement()).isEqualTo(order.settlement());
            assertThat(row.paymentTime()).isEqualTo(Instant.parse(cash));
        });
        assertThat(payments.totals().get("relatedOrderAmount")).isEqualByComparingTo("117");
    }

    @Test
    void onlyReconciledRefundAtClosingTimeIsARefundSettlement() {
        String tenant = UUID.randomUUID().toString(), connector = UUID.randomUUID().toString();
        String cash = "2026-08-19T02:40:54Z";
        var closed = Timestamp.from(Instant.parse("2026-12-10T07:46:15Z"));
        for (String no : List.of("REFUND", "RETURN", "REVIEW", "RECEIPT")) {
            long id = order(tenant, no, 1, "C", "门店", "沪", "EMP", "销售", cash, 117, 0);
            insertPayment(tenant, no + "-1", id, cash, 117, "CHECKED", null);
            jdbc.update("UPDATE order_sales_order SET order_status_code='COMPLETED',payment_status_code='PAID',"
                    + "paid_amount=117,settlement_not_before=?,settlement_reduction_amount=? WHERE id=?",
                    no.equals("RECEIPT") ? null : closed, no.equals("RETURN") ? 273 : 741, id);
            jdbc.update("INSERT INTO order_dhb_sales_return(tenant_id,connector_id,return_no,source_no,order_id,"
                    + "status_code,returned_at,version_at,net_amount,items_json) VALUES(?,?,?,?,?,'finished',?,?,273,'[]')",
                    tenant, connector, "TH"+no, no, id, closed, closed);
            if (!no.equals("RETURN")) {
                for (int amount : List.of(195,273)) {
                    jdbc.update("INSERT INTO order_dhb_receipt_reversal(tenant_id,connector_id,reversal_no,source_no,order_id,"
                            + "payment_id,receipt_no,gross_amount,reversed_amount,order_net_paid,occurred_at,applied_at)"
                            + " VALUES(?,?,?,?,?,?,?,585,?,117,?,?)", tenant, connector, no+amount, no, id, id, no+"-1",
                            amount, no.equals("REVIEW") ? Timestamp.from(Instant.parse(cash)) : closed, closed);
                }
            }
        }
        for (String code : List.of("REFUND", "RETURN", "REVIEW", "RECEIPT")) {
            var orders = store.orders(tenant, 0, 20, new OrderCriteria(
                    null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                    null,null,null,null,Map.of(),null,null,null,code, null));
            assertThat(orders.items()).extracting(row -> row.orderNo()).containsExactly(code);
            var payments = store.payments(tenant, 0, 20, new PaymentCriteria(
                    null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                    null,null,null,null,Map.of(),null,null,code));
            assertThat(payments.items()).extracting(row -> row.orderNo()).containsExactly(code);
            assertThat(payments.items().getFirst().settlement().methodCode()).isEqualTo(code);
        }
    }

    @Test
    void orderAndPaymentListsExposeManualReasonsWithoutChangingAmountsOrLeakingOtherTenants() {
        String tenant=UUID.randomUUID().toString(), other=UUID.randomUUID().toString();
        long id=order(tenant,"PROTECTED",1L,"C","门店","REGION","EMP","员工","2026-09-01T00:00:00Z",26,0);
        insertPayment(tenant,"PAY-PROTECTED",id,"2026-09-02T00:00:00Z",26,"CHECKED",null);
        jdbc.update("UPDATE order_sales_order SET remark='原156元，部分退货后应收26元' WHERE tenant_id=?",tenant);
        jdbc.update("UPDATE order_payment_record SET remark='凭证实际到账26元' WHERE tenant_id=?",tenant);
        for(String t:List.of(tenant,other))
            jdbc.update("INSERT INTO order_manual_sync_protection(tenant_id,connector_id,source_no,order_id,reason,operation_id,created_by) VALUES(?,?,?,?,?,?,?)",
                    t,UUID.randomUUID().toString(),"DH.TEST",id,t.equals(tenant)?"用户确认部分退货":"其他租户机密",UUID.randomUUID().toString(),"reviewer");
        var orders=store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null));
        var payments=store.payments(tenant,0,20,allocationCriteria(null,null));
        var review=orders.items().getFirst().syncReview();
        assertThat(review.remark()).contains("部分退货");
        assertThat(review.protections()).singleElement().satisfies(p -> {
            assertThat(p.reason()).isEqualTo("用户确认部分退货"); assertThat(p.recordedAt()).isNotNull();
        });
        assertThat(payments.items().getFirst().syncReview().remark()).contains("实际到账26元","部分退货");
        assertThat(payments.items().getFirst().syncReview().protections()).isEqualTo(review.protections());
        assertThat(payments.items().getFirst().paidAmount()).isEqualByComparingTo("26");
    }

    @Test
    void crossCitySaleAndCollectionFollowThePageRoleForRowsTotalsDetailsAndOptions() {
        String tenant=UUID.randomUUID().toString();
        long sale=order(tenant,"ZS-SUZHOU",1L,"C","苏州客户","SUZHOU","ZS","张三","2026-10-01T00:00:00Z",100,0);
        long other=order(tenant,"LS-WUXI",2L,"C2","无锡客户","WUXI","LS","李四","2026-10-01T00:00:00Z",300,0);
        allocationLine(tenant,sale,1,71,"100");
        allocationLine(tenant,other,1,72,"300");
        jdbc.update("UPDATE order_sales_order SET register_assignment_id=1,register_employee_code=owner_employee_code,"
                + "register_order_date=order_date,register_department_id=CASE WHEN id=? THEN 20 ELSE 10 END WHERE tenant_id=?",sale,tenant);
        insertPayment(tenant,"LS-COLLECT",sale,"2026-10-03T00:00:00Z",50,"CHECKED",null);
        insertPayment(tenant,"ZS-COLLECT",other,"2026-10-03T00:00:00Z",60,"CHECKED",null);
        jdbc.update("UPDATE order_payment_record SET payment_owner_evidence='已核实',payment_owner_code=CASE WHEN order_id=? THEN 'LS' ELSE 'ZS' END,"
                + "payment_owner_department_id=CASE WHEN order_id=? THEN 10 ELSE 20 END WHERE tenant_id=?",sale,sale,tenant);
        var user=UUID.randomUUID();
        var caller=new com.rigour.shared.context.CallerIdentity("TENANT",user,UUID.fromString(tenant),user,null,
                UUID.randomUUID(),0,0,0,java.util.Set.of(),java.util.Set.of("order:register-lines:read","order:register-payments:read","order:register-orders:read"));
        var all=new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("ALL",List.of());
        var dept=new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("SPECIFIED",List.of("20"));
        var iam=org.mockito.Mockito.mock(com.rigour.tenant.iam.client.SupplyAuthorizationClient.class);
        java.util.function.Function<String,com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView> policy=action -> {
            String mode=action.contains("lines")?"SELF":(action.contains("payments") || action.equals("order:payment:check") || action.equals("order:monthly-performance:export"))?"DEPARTMENT":"ALL";
            return new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView("ACTIVE",caller.tenantId(),user,"ZS",1,1,1,1,
                    caller.permissions(),action,true,List.of(new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Clause(
                    user,"ORDER",mode,mode.equals("DEPARTMENT")?dept:all,all,all,false)),all,all);
        };
        org.mockito.Mockito.when(iam.authorization(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> policy.apply(inv.getArgument(1)));
        TestAuthorizationContext.set(caller);
        var scopes=new OrderDataScope(iam,jdbc);
        var register=new JdbcOrderRegisterStore(jdbc,scopes);
        try(var ctx=com.rigour.tenant.iam.client.SupplyAuthorizationContext.open(iam,caller,policy.apply("supply:application:access"))) {
            var lines=register.lines(tenant,0,20,linesWithReceiptRange(null,null));
            assertThat(lines.total()).isEqualTo(1);
            assertThat(lines.items().getFirst().orderNo()).isEqualTo("ZS-SUZHOU");
            assertThat(lines.totals().get("payableAmount")).isEqualByComparingTo("100");
            assertThat(register.payments(tenant,0,20,allocationCriteria(null,null)).items())
                    .extracting(row -> row.paymentNo()).containsExactly("ZS-COLLECT");
            var monthly = com.rigour.order.application.service.sales.RegisterPage.duringExport(
                    "order:monthly-performance:export", () -> register.monthlyPerformance(tenant,
                            Instant.parse("2026-09-30T16:00:00Z"),Instant.parse("2026-10-31T16:00:00Z")));
            assertThat(monthly.stream().map(r -> r.receivedAmount()).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("60");
            var outside = jdbc.queryForObject("SELECT id FROM order_payment_record WHERE tenant_id=? AND payment_no='LS-COLLECT'",Long.class,tenant);
            assertThatThrownBy(() -> register.checkPayment(tenant,outside,"TXN-SCOPE",1,"Z",Instant.now()))
                    .hasMessageContaining("回款记录不存在");
            var opts=new JdbcPaymentFilterStore(jdbc,scopes);
            var page=com.rigour.order.application.service.sales.RegisterPage.LINES;
            assertThat(opts.visible(tenant,page).products()).extracting(p -> p.id()).containsExactly("71");
            assertThat(opts.visible(tenant,page).areas()).containsExactly("SUZHOU");
            assertThat(opts.visible(tenant,com.rigour.order.application.service.sales.RegisterPage.ORDERS).departments()).containsKeys(10L,20L);
            scopes.requireRegisterOrder(tenant,sale,page);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> scopes.requireRegisterOrder(tenant,other,page))
                    .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        } finally { TestAuthorizationContext.clear(); }
    }

    private static PaymentCriteria cancelledCriteria(String orderNo,String customerName) {
        return new PaymentCriteria(orderNo,null,customerName,null,null,null,null,null,null,null,null,null,
                "CANCELLED",null,null,null,null,null,null,null,null,null,Map.of(), null, null, null);
    }

    @Test
    void cancelledSourceReceiptsAreQueryableWithoutCreatingPaymentsOrCountingMoney() {
        String tenant=UUID.randomUUID().toString(),connector=UUID.randomUUID().toString();
        long orderId=order(tenant,"EXISTING",1L,"C1","来源客户","HZ","E1","创建人","2026-09-01T00:00:00Z",100,0);
        insertPayment(tenant,"REAL-CANCELLED",orderId,"2026-09-02T00:00:00Z",10,"CANCELLED",null);
        for (String no:List.of("VOID-A","VOID-B","REAL-CANCELLED")) {
            jdbc.update("INSERT INTO order_sync_receipt(tenant_id,connector_id,receipt_no,source_order_no,customer_id,amount,occurred_at,source_status,checksum,state) VALUES(?,?,?,?,1,78,'2026-08-20','CANCELLED',?,'CANCELLED')",
                    tenant,connector,no,"MISSING-"+no,no);
        }
        jdbc.update("UPDATE order_payment_record SET connector_id=?,source_document_no='REAL-CANCELLED' WHERE tenant_id=?",connector,tenant);
        var page=store.payments(tenant,0,20,cancelledCriteria(null,null));
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.items()).extracting(r->r.paymentNo()).containsExactly("REAL-CANCELLED","VOID-A","VOID-B");
        assertThat(page.items().get(1).id()).isNull();
        assertThat(page.items().get(1).orderId()).isNull();
        assertThat(page.items().get(1).paidAmount()).isEqualByComparingTo("78");
        assertThat(page.totals().get("receivedAmount")).isZero();
        assertThat(page.totals().get("checkedAmount")).isZero();
        assertThat(store.payments(tenant,1,1,cancelledCriteria(null,null)).items()).extracting(r->r.paymentNo()).containsExactly("VOID-A");
        assertThat(store.payments(tenant,0,20,cancelledCriteria("MISSING-VOID-B","来源客户")).total()).isEqualTo(1);
        assertThat(store.payments(UUID.randomUUID().toString(),0,20,cancelledCriteria(null,null)).total()).isZero();
        var restricted=org.mockito.Mockito.mock(OrderDataScope.class);
        org.mockito.Mockito.when(restricted.predicate(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.eq("o."),org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(new OrderDataScope.Predicate("o.owner_employee_code=?",List.of("E1")));
        org.mockito.Mockito.when(restricted.registerPredicate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new OrderDataScope.Predicate("o.owner_employee_code=?",List.of("E1")));
        assertThat(new JdbcOrderRegisterStore(jdbc,restricted).payments(tenant,0,20,cancelledCriteria(null,null)).total()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_payment_record WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(1);
    }

    @Test
    void historicalDepartmentRequiresTheSameTenantOrderOwnerAndSaleTime() {
        String tenant=UUID.randomUUID().toString();
        long id=order(tenant,"HISTORY",1L,"C1","客户甲","HZ","A","建单人","2026-09-01T00:00:00Z",100,0);
        jdbc.update("""
                INSERT INTO order_register_history_department
                    (tenant_id,order_id,employee_code,order_date,department_id,department_name,basis,evidence_key)
                SELECT tenant_id,id,owner_employee_code,order_date,28,'原部门','PUBLISHED_CITY','CITY'
                FROM order_sales_order WHERE tenant_id=? AND id=?
                """,tenant,id);
        assertThat(store.findOrder(tenant,"HISTORY").orElseThrow().departmentId()).isEqualTo(28L);
        jdbc.update("UPDATE order_sales_order SET owner_employee_code='B' WHERE tenant_id=? AND id=?",tenant,id);
        assertThat(store.findOrder(tenant,"HISTORY").orElseThrow().departmentId()).isNull();
        jdbc.update("UPDATE order_sales_order SET owner_employee_code='A',order_date=DATE_ADD(order_date,INTERVAL 1 DAY) WHERE tenant_id=? AND id=?",tenant,id);
        assertThat(store.findOrder(tenant,"HISTORY").orElseThrow().departmentId()).isNull();
    }

    @Test
    void orderAndLineSearchUseDistinctPaymentOwnersWithoutMultiplyingTotals() {
        String tenant=UUID.randomUUID().toString();
        long a=order(tenant,"PAY-OWNER-A",1L,"C1","客户甲","HZ","ORDER-STAFF","创建人","2026-09-01T00:00:00Z",100,0);
        long b=order(tenant,"PAY-OWNER-B",2L,"C2","客户乙","HZ","LI","创建人","2026-09-01T00:00:00Z",200,0);
        insertLine(tenant,a,1,"商品甲","40");
        insertLine(tenant,a,2,"商品乙","60");
        insertLine(tenant,b,1,"商品丙","200");
        for (String no : List.of("LI-1","LI-2","WANG","PENDING","CANCELLED","DELETED","ZERO")) {
            insertPayment(tenant,no,a,"2026-09-02T00:00:00Z","ZERO".equals(no)?0:10,"CANCELLED".equals(no)?"CANCELLED":"RECEIVED",null);
        }
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='LI',payment_owner_name='李四',payment_owner_evidence='首次同步客户归属' WHERE tenant_id=? AND payment_no IN ('LI-1','LI-2')",tenant);
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='WANG',payment_owner_name='王五',payment_owner_evidence='人工核实' WHERE tenant_id=? AND payment_no='WANG'",tenant);
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='INVALID',payment_owner_name='无效回款人',payment_owner_evidence='核实',deleted=CASE WHEN payment_no='DELETED' THEN 1 ELSE 0 END WHERE tenant_id=? AND payment_no IN ('CANCELLED','DELETED','ZERO')",tenant);
        insertPayment(UUID.randomUUID().toString(),"OTHER-TENANT",a,"2026-09-02T00:00:00Z",10,"RECEIVED",null);
        jdbc.update("UPDATE order_sales_order SET paid_amount=40,unpaid_amount=60 WHERE tenant_id=? AND id=?",tenant,a);
        var orderCriteria=new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(),"LI", null, null, null, null);
        var lineCriteria=new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(),"LI");
        var orders=store.orders(tenant,0,1,orderCriteria);
        var lines=store.lines(tenant,0,1,lineCriteria);
        assertThat(orders.total()).isEqualTo(1);
        assertThat(orders.items().getFirst().id()).isEqualTo(a);
        assertThat(orders.items().getFirst().ownerEmployeeCode()).isEqualTo("ORDER-STAFF");
        assertThat(orders.items().getFirst().paymentOwnerNames()).containsExactlyInAnyOrder("李四","王五","待补齐");
        var contributions=orders.items().getFirst().paymentContributions();
        assertThat(contributions).hasSize(4);
        assertThat(contributions.stream().map(c -> c.basis()).toList()).containsExactlyInAnyOrder(
                "CUSTOMER_SNAPSHOT","CUSTOMER_SNAPSHOT","RECORDED","PENDING");
        assertThat(contributions.stream().map(c -> c.amount()).reduce(BigDecimal.ZERO,BigDecimal::add))
                .isEqualByComparingTo("40");
        assertThat(lines.items().getFirst().paymentContributions()).containsExactlyInAnyOrderElementsOf(contributions);
        assertThat(orders.totals().get("payableAmount")).isEqualByComparingTo("100");
        assertThat(orders.totals().get("paidAmount")).isEqualByComparingTo("40");
        assertThat(orders.totals().get("periodReceiptAmount")).isEqualByComparingTo("20");
        assertThat(lines.totals().get("periodReceiptAmount")).isEqualByComparingTo("20");
        assertThat(lines.total()).isEqualTo(2);
        assertThat(lines.items().getFirst().paymentOwnerNames()).containsExactlyInAnyOrder("李四","王五","待补齐");
        assertThat(lines.totals().get("orderAmount")).isEqualByComparingTo("100");
        assertThat(lines.totals().get("receivedAmount")).isEqualByComparingTo("40");
        for(String code:List.of("ORDER-STAFF","INVALID")) {
            assertThat(store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(),code, null, null, null, null)).total()).isZero();
            assertThat(store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(),code)).total()).isZero();
        }
        assertThat(store.findOrder(tenant,"PAY-OWNER-B").orElseThrow().paymentOwnerNames()).isEmpty();
    }

    @Test
    void payrollUsesTheVerifiedClosingReceiptBehindTheOrderListOwners() throws Exception {
        String tenant = UUID.randomUUID().toString();
        String connector = UUID.randomUUID().toString();
        long orderId = order(tenant, "PAYROLL-OWNER", 1L, "C1", "交接客户", "HZ",
                "A", "录入人员", "2026-09-01T00:00:00Z", 1000, 0);
        jdbc.update("""
                UPDATE order_sales_order
                SET order_status_code='SUBMITTED',data_quality_status_code='COMPLETE',
                    register_assignment_id=1,register_employee_code=owner_employee_code,
                    register_order_date=order_date,register_department_id=23
                WHERE tenant_id=? AND id=?
                """, tenant, orderId);
        jdbc.update("UPDATE order_sales_order SET payment_status_code='PAID',paid_amount=1000,unpaid_amount=0 WHERE id=?", orderId);
        insertLine(tenant, orderId, 1, "台呢", "1000");
        insertPayment(tenant, "PAYROLL-A", orderId, "2026-09-20T04:00:00Z", 600, "CHECKED", null);
        insertPayment(tenant, "PAYROLL-UNCHECKED", orderId, "2026-09-25T04:00:00Z", 2000, "RECEIVED", null);
        insertPayment(tenant, "PAYROLL-B", orderId, "2026-10-01T17:30:00Z", 400, "RECEIVED", null);
        insertPayment(tenant, "PAYROLL-LATE", orderId, "2026-10-03T04:00:00Z", 300, "CHECKED", null);
        jdbc.update(
                """
                UPDATE order_payment_record
                SET payment_owner_code='A',payment_owner_name='张三',payment_owner_evidence='人工核实'
                WHERE tenant_id=? AND payment_no IN ('PAYROLL-A','PAYROLL-UNCHECKED','PAYROLL-LATE')
                """, tenant);
        jdbc.update(
                """
                INSERT INTO order_sync_receipt(tenant_id,connector_id,receipt_no,source_order_no,customer_id,
                                               amount,occurred_at,source_status,checksum,state)
                VALUES (?,?,'SOURCE-B','PAYROLL-OWNER',1,400,'2026-10-01 17:30:00','CONFIRMED','source-b','CONFIRMED')
                """, tenant, connector);
        jdbc.update(
                """
                UPDATE order_payment_record
                SET connector_id=?,source_document_no='SOURCE-B',payment_owner_code='B',
                    payment_owner_name='李四',payment_owner_evidence='首次同步客户归属',
                    payment_owner_region_code='NB'
                WHERE tenant_id=? AND payment_no='PAYROLL-B'
                """, connector, tenant);
        assertThat(store.findOrder(tenant, "PAYROLL-OWNER").orElseThrow().paymentOwnerNames())
                .containsExactlyInAnyOrder("张三", "李四");

        var config = new MybatisConfiguration();
        config.addMapper(OrderCostSourceMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(config);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OrderCostSourceMapper.class);
        var repository = new MybatisPlusOrderCostSourceRepository(mapper, null);
        var october = LocalDate.of(2026, 10, 1);
        var octoberEnd = october.plusMonths(1).minusDays(1);
        assertThat(repository.payrollSettlements(tenant, "A", october.minusMonths(1), october.minusDays(1)))
                .isEmpty();
        // 仅来源确认、尚未在本地核销时，不能算结清。核销后 A 收 600，B 收 400 并结清，仅 B 计整单 1000，后续溢收不改变归属。
        assertThat(repository.payrollSettlements(tenant, "A", october, octoberEnd)).isEmpty();
        assertThat(repository.payrollSettlements(tenant, "B", october, octoberEnd)).isEmpty();
        jdbc.update("UPDATE order_payment_record SET payment_status_code='CHECKED' WHERE tenant_id=? AND payment_no='PAYROLL-B'", tenant);
        assertThat(repository.payrollSettlements(tenant, "A", october, octoberEnd)).isEmpty();
        assertThat(repository.payrollSettlements(TENANT, "B", october, octoberEnd)).isEmpty();
        var employees = List.of("A", "B", "C");
        var settlementBatch = repository.payrollSettlementsBatch(tenant, employees, october, octoberEnd);
        assertThat(settlementBatch).containsEntry("A", List.of()).containsEntry("C", List.of())
                .containsEntry("B", repository.payrollSettlements(tenant, "B", october, octoberEnd));
        var lineBatch = repository.payrollLinesBatch(tenant, employees, october, octoberEnd, List.of());
        assertThat(lineBatch).containsEntry("B", List.of()).containsEntry("C", List.of())
                .containsEntry("A", repository.payrollLines(tenant, "A", null, octoberEnd));
        assertThat(lineBatch.get("A")).singleElement().satisfies(line -> {
            assertThat(line.orderId()).isEqualTo(Long.toString(orderId));
            assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
            assertThat(line.departmentId()).isEqualTo(23L);
        });
        assertThat(repository.payrollSettlements(tenant, "B", october, octoberEnd))
                .singleElement()
                .satisfies(
                        settlement -> {
                            assertThat(settlement.orderAmount()).isEqualByComparingTo("1000");
                            assertThat(settlement.verifiedPaidAmount()).isEqualByComparingTo("1000");
                            assertThat(settlement.orderCityCode()).isEqualTo("HZ");
                            assertThat(settlement.originalEmployeeCode()).isEqualTo("A");
                            assertThat(settlement.originalDepartmentId()).isEqualTo(23L);
                            assertThat(settlement.paymentOwnerCode()).isEqualTo("B");
                            assertThat(settlement.paymentOwnerName()).isEqualTo("李四");
                            assertThat(settlement.paymentOwnerEvidence()).isEqualTo("首次同步客户归属");
                            assertThat(settlement.paymentNo()).isEqualTo("PAYROLL-B");
                            assertThat(settlement.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                            assertThat(settlement.qualityStatus()).isEqualTo("COMPLETE");
                            assertThat(settlement.lines()).singleElement()
                                    .satisfies(line -> {
                                        assertThat(line.productName()).isEqualTo("台呢");
                                        assertThat(line.quantity()).isEqualByComparingTo("1");
                                        assertThat(line.lineAmount()).isEqualByComparingTo("1000");
                                    });
                        });
        // 薪酬取末笔不改变经营台账的 600、400 贡献明细。
        assertThat(jdbc.queryForList("""
                SELECT contribution FROM order_sales_settlement_contribution_v
                WHERE tenant_id=? AND order_id=? ORDER BY seq
                """, BigDecimal.class, tenant, orderId))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("600"), new BigDecimal("400"));
        jdbc.update("UPDATE order_payment_record SET payment_owner_evidence=NULL WHERE tenant_id=? AND payment_no='PAYROLL-B'", tenant);
        var pending = repository.payrollSettlementsBatch(tenant, employees, october, octoberEnd);
        assertThat(pending.get("C")).isEmpty();
        for (String code : List.of("A", "B")) {
            assertThat(pending.get(code)).isEqualTo(repository.payrollSettlements(tenant, code, october, octoberEnd))
                    .singleElement().satisfies(row -> {
                        assertThat(row.paymentNo()).isEqualTo("PAYROLL-B");
                        assertThat(row.qualityStatus()).isEqualTo("PAYMENT_OWNER_PENDING");
                        assertThat(row.paymentOwnerCode()).isNull();
                    });
        }
    }

    @Test
    void newReceiptUsesCurrentCustomerOwnerAndFreezesItAcrossTransfers() {
        String tenant=UUID.randomUUID().toString();
        long orderId=order(tenant,"RESOLVE-O",1L,"C1","归属客户","HZ","ZHANG","张三","2026-09-01T00:00:00Z",100,0);
        insertPayment(tenant,"RESOLVE-P",orderId,"2026-09-02T00:00:00Z",100,"CHECKED",null);
        long id=jdbc.queryForObject("SELECT id FROM order_payment_record WHERE tenant_id=?",Long.class,tenant);
        jdbc.update("UPDATE order_payment_record SET customer_id=1,collector_staff_code='RECORDER' WHERE tenant_id=?",tenant);
        var owners=org.mockito.Mockito.mock(com.rigour.order.application.port.out.OrderAttributionClient.class);
        var actor=new com.rigour.shared.context.CallerIdentity("SERVICE",UUID.randomUUID(),UUID.fromString(tenant),null,null,UUID.randomUUID(),0,0,0,java.util.Set.of(),java.util.Set.of());
        try(var context=org.mockito.Mockito.mockStatic(com.rigour.shared.context.AuthorizationContext.class)) {
            context.when(com.rigour.shared.context.AuthorizationContext::requireCurrent).thenReturn(actor);
            var history=org.mockito.Mockito.mock(OrderRegisterDepartmentWriter.class);
            org.mockito.Mockito.when(history.paymentAssignment(tenant,"LI",Instant.parse("2026-09-02T00:00:00Z")))
                    .thenReturn(new com.rigour.order.application.port.out.HrEmployeeDisplayClient.Assignment(99,12,"杭州二部"));
            var resolver=new PaymentOwnerResolver(jdbc,owners,history);
            // 查询暂失败时不能用旧订单业务员替代新的回款人。
            org.mockito.Mockito.when(owners.resolve(actor,1L)).thenThrow(new IllegalStateException("暂不可用"));
            resolver.resolve(tenant,id);
            assertThat(jdbc.queryForObject("SELECT payment_owner_code FROM order_payment_record WHERE id=?",String.class,id)).isNull();
            var current=new com.rigour.merchant.api.v1.model.CustomerOrderAttributionView(tenant,1L,"C1","归属客户","LI","李四",12L,"杭州二部",java.util.List.of(12L),"HZ",java.util.List.of("HZ"),"v2",2,1,1,Instant.parse("2026-11-09T00:00:00Z"),true,null);
            org.mockito.Mockito.doReturn(current).when(owners).resolve(actor,1L);
            resolver.resolve(tenant,id);
            assertThat(jdbc.queryForObject("SELECT payment_owner_code FROM order_payment_record WHERE id=?",String.class,id)).isEqualTo("LI");
            assertThat(jdbc.queryForObject("SELECT payment_owner_department_id FROM order_payment_record WHERE id=?",Long.class,id)).isEqualTo(12L);
            assertThat(jdbc.queryForObject("SELECT payment_owner_evidence FROM order_payment_record WHERE id=?",String.class,id)).contains("首次同步客户归属","v2");
            org.mockito.Mockito.clearInvocations(owners);
            resolver.resolve(tenant,id);
            org.mockito.Mockito.verifyNoInteractions(owners);
            assertThat(jdbc.queryForObject("SELECT collector_staff_code FROM order_payment_record WHERE id=?",String.class,id)).isEqualTo("RECORDER");
            assertThat(jdbc.queryForObject("SELECT paid_amount FROM order_payment_record WHERE id=?",java.math.BigDecimal.class,id)).isEqualByComparingTo("100");
            org.assertj.core.api.Assertions.assertThatThrownBy(()->resolver.requireStableBasis(tenant,id,1L,Instant.parse("2026-09-03T00:00:00Z"))).hasMessageContaining("归属已确认");
        }
    }

    @Test
    void cityDefaultOrderKeepsVerifiedCollectionWhileSalesEvidenceRequiresReview() throws Exception {
        String tenant = UUID.randomUUID().toString();
        long orderId = order(tenant, "DHB-DEFAULT", 1L, "C1", "来源客户", "NB", "CITY-MANAGER", "城市负责人",
                "2026-11-04T03:00:00Z", 156, 0);
        jdbc.update("""
                UPDATE order_sales_order
                SET order_status_code='SUBMITTED',data_quality_status_code='COMPLETE',source_system_code='DINGHUOBAO',
                    synced_by='系统自动同步',register_assignment_id=1,register_employee_code=owner_employee_code,
                    register_order_date=order_date,register_department_id=23,remark=?
                WHERE tenant_id=? AND id=?
                """, "来源业务说明\n订货宝订单未设置业务员，按宁波市城市负责人默认归属：城市负责人", tenant, orderId);
        insertLine(tenant, orderId, 1, "方便面", "156");
        jdbc.update("UPDATE order_sales_order SET paid_amount=156,unpaid_amount=0,payment_status_code='PAID' WHERE id=?", orderId);
        insertPayment(tenant, "DHB-CLOSED", orderId, "2026-11-18T02:00:00Z", 156, "CHECKED", null);
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='PAYER',payment_owner_name='结清回款人',"
                + "payment_owner_evidence='人工核实' WHERE tenant_id=? AND order_id=?", tenant, orderId);

        var config = new MybatisConfiguration();
        config.addMapper(OrderCostSourceMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(config);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OrderCostSourceMapper.class);
        var repository = new MybatisPlusOrderCostSourceRepository(mapper, null);
        var november = LocalDate.of(2026, 11, 1);
        var through = november.withDayOfMonth(30);
        assertThat(repository.payrollLines(tenant, "CITY-MANAGER", null, through)).singleElement().satisfies(line -> {
            assertThat(line.employeeCode()).isEqualTo("CITY-MANAGER");
            assertThat(line.departmentId()).isEqualTo(23L);
            assertThat(line.cityCode()).isEqualTo("NB");
        });
        var result = repository.payrollSettlements(tenant, "PAYER", november, through);
        assertThat(repository.payrollSettlementsBatch(tenant, List.of("CITY-MANAGER", "PAYER"), november, through))
                .containsEntry("CITY-MANAGER", List.of()).containsEntry("PAYER", result);
        assertThat(result).singleElement().satisfies(settlement -> {
            assertThat(settlement.originalEmployeeCode()).isNull();
            assertThat(settlement.originalDepartmentId()).isNull();
            assertThat(settlement.bookedEmployeeCode()).isEqualTo("CITY-MANAGER");
            assertThat(settlement.orderCityCode()).isEqualTo("NB");
            assertThat(settlement.paymentOwnerCode()).isEqualTo("PAYER");
            assertThat(settlement.paymentOwnerEvidence()).isEqualTo("人工核实");
            assertThat(settlement.orderAmount()).isEqualByComparingTo("156");
            assertThat(settlement.verifiedPaidAmount()).isEqualByComparingTo("156");
            assertThat(settlement.qualityStatus()).isEqualTo("COMPLETE");
            assertThat(settlement.lines()).hasSize(1);
        });

        jdbc.update("""
                INSERT INTO order_attribution_snapshot(tenant_id,order_id,state,employee_code,employee_name,
                    department_id,department_name,department_path,region_code,region_path,source_version,
                    customer_revision,employee_revision,organization_version,resolved_at,frozen_at,revision)
                VALUES(?,?,'FROZEN','VERIFIED-SELLER','核定销售',7,'宁波市','[]','NB','[]','REVIEW:test',
                    0,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),1)
                """, tenant, orderId);
        assertThat(repository.payrollSettlements(tenant, "PAYER", november, through)).singleElement().satisfies(settlement -> {
            assertThat(settlement.originalEmployeeCode()).isEqualTo("VERIFIED-SELLER");
            assertThat(settlement.originalDepartmentId()).isEqualTo(7L);
            assertThat(settlement.bookedEmployeeCode()).isNull();
            assertThat(settlement.paymentOwnerCode()).isEqualTo("PAYER");
            assertThat(settlement.verifiedPaidAmount()).isEqualByComparingTo("156");
        });
    }

    @Test
    void paymentOwnerPendingDoesNotFallBackToOrderAndConfirmedSnapshotIsFrozen() {
        String tenant=UUID.randomUUID().toString();
        long orderId=order(tenant,"OWNER-O",1L,"C1","交接客户","HZ","ZHANG","张三","2026-09-01T00:00:00Z",100,0);
        insertPayment(tenant,"OWNER-P",orderId,"2026-09-02T00:00:00Z",100,"CHECKED",null);
        var page=store.payments(tenant,0,20,allocationCriteria(null,null));
        assertThat(page.items().getFirst().paymentOwner().status()).isEqualTo("PENDING");
        assertThat(page.items().getFirst().ownerEmployeeCode()).isEqualTo("ZHANG");
        assertThat(page.totals().get("ownerPendingAmount")).isEqualByComparingTo("100");
        assertThat(page.totals().get("receivedAmount")).isEqualByComparingTo("100");
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='LI',payment_owner_name='李四',payment_owner_evidence='人工确认交接' WHERE tenant_id=?",tenant);
        var owners=org.mockito.Mockito.mock(com.rigour.order.application.port.out.OrderAttributionClient.class);
        new PaymentOwnerResolver(jdbc,owners,org.mockito.Mockito.mock(OrderRegisterDepartmentWriter.class)).resolve(tenant,page.items().getFirst().id());
        org.mockito.Mockito.verifyNoInteractions(owners);
        page=store.payments(tenant,0,20,allocationCriteria(null,null));
        assertThat(page.items().getFirst().paymentOwner().employeeCode()).isEqualTo("LI");
        assertThat(page.totals().get("ownerPendingAmount")).isZero();
        var report=store.monthlyPerformance(tenant,Instant.parse("2026-08-31T16:00:00Z"),Instant.parse("2026-09-30T16:00:00Z"));
        assertThat(report.stream().filter(r->"LI".equals(r.employeeCode())).findFirst().orElseThrow().receivedAmount()).isEqualByComparingTo("100");
        assertThat(report.stream().filter(r->"ZHANG".equals(r.employeeCode())).findFirst().orElseThrow().receivedAmount()).isZero();
    }

    @Test
    void ownedVoucherSyncPreservesMoneyManualFilesAndRemovesOnlyCancelledSourceLinks() {
        String tenant=UUID.randomUUID().toString(); UUID connector=UUID.randomUUID();
        long orderId=order(tenant,"VOUCHER-O",1L,"C1","凭证客户","HZ","E1","业务员","2026-09-01T00:00:00Z",300,0);
        insertPayment(tenant,"VOUCHER-P",orderId,"2026-09-02T00:00:00Z",300,"CHECKED",null);
        jdbc.update("UPDATE order_payment_record SET connector_id=?,source_system_code='DINGHUOBAO',source_record_id='FR1',voucher_keys_json=? WHERE tenant_id=? AND order_id=?",
                connector.toString(),"[\""+tenant+"/manual.png\"]",tenant,orderId);
        long paymentId=jdbc.queryForObject("SELECT id FROM order_payment_record WHERE tenant_id=? AND order_id=?",Long.class,tenant,orderId);
        var before=store.payments(tenant,0,20,allocationCriteria(null,null));
        var sync=new JdbcOrderHistorySyncStore(jdbc,null,null,null,null);
        var command=new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP1","DH1","CONFIRMED",List.of(tenant+"/fund-attachments/a.png",tenant+"/fund-attachments/b.png"));
        assertThat(sync.receiptVouchers(tenant,"tester",command).state()).isEqualTo("SYNCED");
        sync.receiptVouchers(tenant,"tester",command);
        assertThat(jdbc.queryForObject("SELECT JSON_LENGTH(voucher_keys_json) FROM order_payment_record WHERE id=?",Integer.class,paymentId)).isEqualTo(3);
        var after=store.payments(tenant,0,20,allocationCriteria(null,null));
        assertThat(after.totals()).isEqualTo(before.totals());
        assertThat(after.items().getFirst().paidAmount()).isEqualByComparingTo("300");
        assertThat(after.items().getFirst().paymentTime()).isEqualTo(before.items().getFirst().paymentTime());
        assertThat(after.items().getFirst().receiptStatusCode()).isEqualTo("RECEIVED");
        assertThat(after.items().getFirst().confirmationStatusCode()).isEqualTo("CONFIRMED");
        // Even if the same source image belongs to another valid payment document, cancelling one source cannot remove it.
        sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP2","DH1","CONFIRMED",List.of(tenant+"/fund-attachments/a.png")));
        sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP1","DH1","CANCELLED",List.of()));
        assertThat(jdbc.queryForObject("SELECT JSON_LENGTH(voucher_keys_json) FROM order_payment_record WHERE id=?",Integer.class,paymentId)).isEqualTo(2);
        sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP2","DH1","CANCELLED",List.of()));
        assertThat(jdbc.queryForObject("SELECT voucher_keys_json FROM order_payment_record WHERE id=?",String.class,paymentId)).contains("manual.png").doesNotContain("fund-attachments");
        assertThat(store.payments(tenant,0,20,allocationCriteria(null,null)).totals()).isEqualTo(before.totals());
        assertThatThrownBy(()->sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP3","DH1","CONFIRMED",List.of("https://source.test/expired?sign=secret")))).hasMessageContaining("自有对象存储");
        assertThat(sync.receiptVouchers(UUID.randomUUID().toString(),"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP3","DH1","CONFIRMED",List.of())).state()).isEqualTo("PENDING_MAPPING");
    }

    @Test
    void historicalDepartmentEvidenceControlsOrderAndLineTotals() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant,"CITY-SJZ",1L,"C1","石家庄客户","SJZ","E1","同一业务员","2026-10-01T00:00:00Z",100,0);
        long b = order(tenant,"CITY-TS",2L,"C2","唐山客户","TS","E1","同一业务员","2026-10-01T00:00:00Z",80,0);
        insertLine(tenant,a,1,"商品","100");insertLine(tenant,b,1,"商品","80");
        insertPayment(tenant,"CITY-P1",a,"2026-10-02T00:00:00Z",100,"CHECKED",null);
        insertPayment(tenant,"CITY-P2",b,"2026-10-02T00:00:00Z",80,"CHECKED",null);
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='E1',payment_owner_evidence='归属已核实',payment_owner_department_id=CASE WHEN order_id=? THEN 11 ELSE 28 END WHERE tenant_id=?",a,tenant);
        jdbc.update("UPDATE order_sales_order SET register_department_id=CASE WHEN id=? THEN 11 ELSE 28 END,"
                + " register_assignment_id=1,register_employee_code=owner_employee_code,register_order_date=order_date WHERE tenant_id=?",a,tenant);
        var regions = Map.of("SJZ",11L,"TS",28L);
        for (var departments : List.of(java.util.Set.of(27L,11L,28L),java.util.Set.of(11L),java.util.Set.of(28L))) {
            var employees = departments.contains(11L) ? java.util.Set.of("E1") : java.util.Set.<String>of();
            long expected = departments.size()==3 ? 2 : 1;
            var orders = store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,departments,
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,employees,regions,null, null, null, null, null));
            var lines = store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,departments,
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,employees,regions,null));
            var payments = store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,null,null,departments,
                null,null,null,null,null,null,null,null,null,null,null,null,null,null,employees,regions, null, null, null));
            assertThat(orders.total()).isEqualTo(expected);assertThat(lines.total()).isEqualTo(expected);assertThat(payments.total()).isEqualTo(expected);
            String amount = departments.size()==3 ? "180" : departments.contains(11L) ? "100" : "80";
            assertThat(orders.totals().get("payableAmount")).isEqualByComparingTo(amount);
            if (departments.equals(java.util.Set.of(28L))) {
                assertThat(orders.items()).extracting(v -> v.regionCode()).containsExactly("TS");
                assertThat(lines.items()).extracting(v -> v.regionCode()).containsExactly("TS");
                assertThat(payments.items()).extracting(v -> v.regionCode()).containsExactly("TS");
            }
        }
    }

    @Test
    void crossCityOrderLineAndPaymentShareCustomerRegionIndependentlyOfPerformanceDepartment() {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant,"CROSS-001",1L,"CUSTOMER","苏州客户","SUZHOU","ZHANG","张三","2026-11-01T00:00:00Z",10000,0);
        insertLine(tenant,id,1,"商品","10000");
        insertPayment(tenant,"CROSS-P",id,"2026-11-02T00:00:00Z",6000,"CHECKED",null);
        jdbc.update("""
                INSERT INTO order_attribution_snapshot(tenant_id,order_id,state,employee_code,employee_name,
                  department_id,department_name,department_path,region_code,region_path,source_version,
                  customer_revision,employee_revision,organization_version,resolved_at,frozen_at,revision)
                VALUES (?,?,'FROZEN','ZHANG','张三',20,'无锡市部','[5,20]','SUZHOU','["JS","SUZHOU"]','1',1,1,1,NOW(),NOW(),1)
                """,tenant,id);
        jdbc.update("UPDATE order_payment_record SET payment_owner_region_code='WUXI',payment_owner_department_id=20 WHERE tenant_id=?",tenant);
        for (String region : List.of("SUZHOU","JS","WUXI","SU")) {
            var depts=java.util.Set.of(20L);
            var orders=store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,region,null,depts,
                    null,null,null,null,null,null,null,null,null,null,null,null,null,null,null));
            var lines=store.lines(tenant,0,20,new LineCriteria(null,null,null,null,region,null,depts,
                    null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(),null));
            var payments=store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,region,null,depts,
                    null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,Map.of(), null, null, null));
            int count=region.equals("SUZHOU") || region.equals("JS") ? 1 : 0;
            assertThat(orders.total()).isEqualTo(count);
            assertThat(lines.total()).isEqualTo(count);
            assertThat(payments.total()).isEqualTo(count);
            if (count==1) assertThat(payments.items().getFirst().regionCode()).isEqualTo("SUZHOU");
        }
    }

    @Test
    void historyCoverageRequiresFinancialEventsBeforeCutover() {
        HistoryCoverage missing = store.orders(TENANT, 0, 1, new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null)).coverage();
        assertThat(missing.historyComplete()).isFalse();
        assertThat(missing.missingCount()).isEqualTo(2L);
        assertThat(missing.coverageFrom()).isEqualTo(Instant.parse("2026-09-03T16:00:00Z"));
        assertThat(missing.message()).contains("历史资金事件");

        HistoryCoverage covered =
                store.orders(TENANT_COVERED, 0, 1, new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null)).coverage();
        assertThat(covered.historyComplete()).isTrue();
        assertThat(covered.missingCount()).isZero();
    }

    @Test
    void creatorsAreTrimmedDeduplicatedAndStable() {
        List<String> creators = store.creators(TENANT);
        assertThat(creators).containsExactlyInAnyOrder("张三", "赵六", "王五");
        assertThat(creators).hasSize(3);
        assertThat(creators).doesNotContainNull();
        assertThat(creators).allSatisfy(name -> assertThat(name).isEqualTo(name.strip()));
        // 排序受 MySQL 排序规则影响，只校验稳定与升序结果一致，不锁定汉字顺序。
        assertThat(creators).isSortedAccordingTo(java.util.Comparator.naturalOrder());
        assertThat(store.creators(TENANT)).isEqualTo(creators);
        assertThat(store.creators(UUID.randomUUID().toString())).isEmpty();
    }

    @Test
    void invoiceStatusFilterSplitsNotAppliedPendingAndInvoiced() {
        String tenant = UUID.randomUUID().toString();
        long pending = order(tenant, "SO-INV-1", 1L, "C-1", "发票客户甲", "HZ", "EMP-1", "张三", "2026-09-11T05:00:00Z", 10, 0);
        long invoiced = order(tenant, "SO-INV-2", 1L, "C-1", "发票客户乙", "HZ", "EMP-1", "张三", "2026-09-11T06:00:00Z", 20, 0);
        long revoked = order(tenant, "SO-INV-3", 1L, "C-1", "发票客户丙", "HZ", "EMP-1", "张三", "2026-09-11T07:00:00Z", 30, 0);
        long untouched = order(tenant, "SO-INV-4", 1L, "C-1", "发票客户丁", "HZ", "EMP-1", "张三", "2026-09-11T08:00:00Z", 40, 0);
        invoice(tenant, pending, "SO-INV-1", "PENDING");
        invoice(tenant, invoiced, "SO-INV-2", "INVOICED");
        invoice(tenant, revoked, "SO-INV-3", "REVOKED");

        assertThat(orderNumbersWithInvoice(tenant, "PENDING")).containsExactly("SO-INV-1");
        assertThat(orderNumbersWithInvoice(tenant, "INVOICED")).containsExactly("SO-INV-2");
        // 已撤回与无发票行都按“未申请”口径展示。
        assertThat(orderNumbersWithInvoice(tenant, "NOT_APPLIED"))
                .containsExactlyInAnyOrder("SO-INV-3", "SO-INV-4");
        assertThat(untouched).isPositive();
    }

    @Test
    void orderDatesRoundTripStoredUtcInstants() {
        String tenant = UUID.randomUUID().toString();
        order(tenant, "SO-UTC-1", 1L, "C-1", "时间客户", "HZ", "EMP-1", "张三", "2026-08-31T16:00:00Z", 10, 0);

        var page =
                store.orders(
                        tenant,
                        0,
                        10,
                        new OrderCriteria(
                                null, null, null, null, null, null, null,
                                Instant.parse("2026-08-31T16:00:00Z"),
                                Instant.parse("2026-09-01T16:00:00Z"),
                                null, null, null, null, null, null, null, null, null, null, null, null, null));

        assertThat(page.items()).singleElement()
                .satisfies(view -> assertThat(view.orderDate()).isEqualTo(Instant.parse("2026-08-31T16:00:00Z")));
    }

    @Test
    void dhbLinkedFilterMatchesDisplayedDhbOrderNo() {
        String tenant = UUID.randomUUID().toString();
        order(tenant, "SO-DHB-LINK-1", 1L, "C-1", "关联客户", "HZ", "EMP-1", "张三",
                "2026-09-11T05:00:00Z", 10, 0);
        order(tenant, "SO-DHB-LINK-2", 1L, "C-1", "关联客户", "HZ", "EMP-1", "张三",
                "2026-09-11T06:00:00Z", 20, 0);
        jdbc.update(
                "INSERT INTO order_number_mapping(tenant_id,source_system_code,source_object_type,"
                        + " source_object_id,dhb_order_no,internal_order_no,state,evidence,deleted)"
                        + " VALUES(?,'DINGHUOBAO','ORDER','DH-1','DH.20260911.0001','SO-DHB-LINK-1',"
                        + " 'ACTIVE','历史单关联核对',0)",
                tenant);

        assertThat(orderNumbers(tenant, true)).containsExactly("SO-DHB-LINK-1");
        var matched = store.orders(tenant, 0, 20, new OrderCriteria(
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, "0911.0001", null, null, null, null, null, null, null));
        assertThat(matched.items()).extracting(v -> v.orderNo()).containsExactly("SO-DHB-LINK-1");
        assertThat(matched.total()).isEqualTo(1);
        assertThat(matched.totals().get("payableAmount")).isEqualByComparingTo("10");

        assertThat(orderNumbers(tenant, false)).containsExactly("SO-DHB-LINK-2");
        assertThat(orderNumbers(tenant, null))
                .containsExactlyInAnyOrder("SO-DHB-LINK-1", "SO-DHB-LINK-2");
    }

    @Test
    void dhbLinkedFilterReadsHistoryGroupSourceNumbers() {
        String tenant = UUID.randomUUID().toString();
        long linked =
                order(tenant, "SO-DHB-HIST-1", 1L, "C-1", "关联客户", "HZ", "EMP-1", "张三",
                        "2026-09-12T05:00:00Z", 10, 0);
        order(tenant, "SO-DHB-HIST-2", 1L, "C-1", "关联客户", "HZ", "EMP-1", "张三",
                "2026-09-12T06:00:00Z", 20, 0);
        jdbc.update(
                "INSERT INTO order_history_group(tenant_id,id,customer_id,evidence,actor_id,created_at)"
                        + " VALUES(?,?,1,?,?,UTC_TIMESTAMP(6))",
                tenant, "G-DHB-HIST-1", "批量历史关联核对", "tester");
        jdbc.update(
                "INSERT INTO order_history_member(tenant_id,order_id,group_id,baseline_at,opening_paid)"
                        + " VALUES(?,?,?,?,?)",
                tenant, linked, "G-DHB-HIST-1",
                Timestamp.from(Instant.parse("2026-09-03T16:00:00Z")), BigDecimal.ZERO);
        for (String no : List.of("DH.20260912.0001", "DH.20260912.0002")) {
            jdbc.update(
                    "INSERT INTO order_sync_source(tenant_id,connector_id,source_no,customer_id,"
                            + " source_date,amount,payload,checksum,state,group_id,revision)"
                            + " VALUES(?,'CONN-DHB-HIST',?,1,?,10,'{}',?,'BOUND','G-DHB-HIST-1',0)",
                    tenant, no, Timestamp.from(Instant.parse("2026-09-12T05:00:00Z")), "hash-" + no);
        }

        assertThat(orderNumbers(tenant, true)).containsExactly("SO-DHB-HIST-1");
        assertThat(store.orders(tenant, 0, 20, new OrderCriteria(
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, "0912.0002", null, null, null, null, null, null, null)).items())
                .extracting(v -> v.orderNo()).containsExactly("SO-DHB-HIST-1");

        assertThat(orderNumbers(tenant, false)).containsExactly("SO-DHB-HIST-2");
        assertThat(orderNumbersWithDhbNo(tenant))
                .containsEntry("SO-DHB-HIST-1", "DH.20260912.0001+DH.20260912.0002");
    }

    private static java.util.Map<String, String> orderNumbersWithDhbNo(String tenant) {
        return store.orders(
                        tenant,
                        0,
                        50,
                        new OrderCriteria(
                                null, null, null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null))
                .items()
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        view -> view.orderNo(),
                        view -> view.dhbOrderNo() == null ? "" : view.dhbOrderNo()));
    }

    @Test
    void lineReceivedAmountIsAllocatedByLineShareForFullAndPartialPayment() {
        String tenant = UUID.randomUUID().toString();
        long orderId = order(tenant, "SO-LINE-PAY-1", 1L, "C-1", "分摊客户", "HZ", "EMP-1", "张三",
                "2026-09-11T05:00:00Z", 100, 0);
        insertLine(tenant, orderId, 1, "台呢", "60");
        insertLine(tenant, orderId, 2, "皮头", "40");
        insertPayment(tenant, "PAY-LINE-1", orderId, "2026-09-12T05:00:00Z", 50, "RECEIVED", null);

        jdbc.update("UPDATE order_sales_order SET paid_amount=50,unpaid_amount=50 WHERE tenant_id=? AND id=?", tenant, orderId);
        // 部分回款：按明细金额占订单应收的比例分摊（60% / 40%），合计等于订单实收
        var partial = lineStats(tenant, "台呢");
        assertThat(partial.total()).isEqualTo(1);
        assertThat(partial.items().getFirst().receivedAmount()).isEqualByComparingTo("30.00");
        var partialTotals = lineTotals(tenant, null);
        assertThat(partialTotals.get("receivedAmount")).isEqualByComparingTo("50.00");
        assertThat(partialTotals.get("lineAmount")).isEqualByComparingTo("100.00");

        // 全部回款：明细分摊回到各自明细金额
        insertPayment(tenant, "PAY-LINE-2", orderId, "2026-09-13T05:00:00Z", 50, "CHECKED", "TXN-LINE-2");
        jdbc.update("UPDATE order_sales_order SET paid_amount=100,unpaid_amount=0 WHERE tenant_id=? AND id=?", tenant, orderId);
        var full = lineStats(tenant, null);
        assertThat(full.items()).hasSize(2);
        assertThat(full.items())
                .extracting(view -> view.receivedAmount().stripTrailingZeros().toPlainString())
                .containsExactlyInAnyOrder("60", "40");
        assertThat(lineTotals(tenant, null).get("receivedAmount")).isEqualByComparingTo("100.00");
    }

    @Test
    void allThreeListsFilterFrozenDepartmentRegionAndEmployeeAndCreators() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant, "FILTER-A", 1L, "C1", "客户甲", "OLD", "OLD", "旧归属", "2026-09-11T05:00:00Z", 80, 0);
        long b = order(tenant, "FILTER-B", 2L, "C2", "客户乙", "NEW", "E10", "另一人", "2026-09-11T05:00:00Z", 90, 0);
        insertLine(tenant, a, 1, "商品", "100");
        insertLine(tenant, b, 1, "商品", "100");
        insertPayment(tenant, "PAY-A", a, "2026-09-12T05:00:00Z", 10, "CHECKED", null);
        insertPayment(tenant, "PAY-B", b, "2026-09-12T05:00:00Z", 20, "CHECKED", null);
        jdbc.update("UPDATE order_sales_order SET source_creator_name='来源创建人' WHERE tenant_id=? AND id=?", tenant, a);
        jdbc.update("INSERT INTO order_attribution_snapshot(tenant_id,order_id,state,employee_code,employee_name,"
                + "department_id,department_name,department_path,region_code,region_path,source_version,"
                + "customer_revision,employee_revision,organization_version,resolved_at,frozen_at,revision)"
                + " VALUES(?,?,'FROZEN','E1','新归属',11,'武汉市','[]','NEW','[]','v1',1,1,1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),1)", tenant, a);
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='E1',payment_owner_name='回款负责人',payment_owner_evidence='确认交接',payment_owner_department_id=11 WHERE tenant_id=? AND order_id=?",tenant,a);
        for (java.util.Set<Long> departments : java.util.List.of(java.util.Set.of(11L), java.util.Set.of(12L))) {
            long expected = departments.contains(11L) ? 1 : 0;
            var orders = store.orders(tenant, 0, 20, new OrderCriteria(null,null,null,null,"NEW","E1",departments,
                    null,null,null,null,null,null,null,null,null,null,null,"来源创建人", null, null, java.util.Set.of("E1")));
            var lines = store.lines(tenant, 0, 20, new LineCriteria(null,null,null,null,"NEW","E1",departments,
                    null,null,null,null,null,null,null,null,null,null, null, null, null, null, java.util.Set.of("E1")));
            var payments = store.payments(tenant, 0, 20, new PaymentCriteria(null,null,null,null,"NEW","E1",departments,
                    null,null,null,null,null,null,null,null,null,null,"来源创建人", null, null, null, java.util.Set.of("E1")));
            assertThat(orders.total()).isEqualTo(expected);
            assertThat(lines.total()).isEqualTo(expected);
            assertThat(payments.total()).isEqualTo(expected);
            if (expected == 1) {
                assertThat(orders.items().getFirst().orderNo()).isEqualTo("FILTER-A");
                assertThat(lines.items().getFirst().orderNo()).isEqualTo("FILTER-A");
                assertThat(payments.items().getFirst().orderNo()).isEqualTo("FILTER-A");
            }
        }
        assertThat(store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,
                null,null,null,null,null,null,null,null,"不存在的创建人", null, null, null)).total()).isZero();
    }

    @Test
    void orderDiscountFilterAndSortingApplyBeforePaginationAndToTotals() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant, "SORT-A", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 80, 0);
        long b = order(tenant, "SORT-B", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 150, 0);
        long c = order(tenant, "SORT-C", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 100, 0);
        insertLine(tenant, a, 1, "商品", "100");
        insertLine(tenant, b, 1, "商品", "200");
        insertLine(tenant, c, 1, "商品", "100");
        for (String sort : List.of("payableAmount", "discountAmount", "discountRate")) {
            var criteria = orderDiscountCriteria(true, sort, "desc");
            var first = store.orders(tenant, 0, 1, criteria);
            assertThat(first.total()).isEqualTo(2);
            assertThat(first.items().getFirst().orderNo()).isEqualTo("SORT-B");
            assertThat(first.totals().get("payableAmount")).isEqualByComparingTo("230");
            assertThat(first.totals().get("discountAmount")).isEqualByComparingTo("70");
            assertThat(store.orders(tenant, 1, 1, criteria).items().getFirst().orderNo()).isEqualTo("SORT-A");
            assertThat(store.orders(tenant, 0, 1, orderDiscountCriteria(true, sort, "asc")).items().getFirst().orderNo()).isEqualTo("SORT-A");
        }
        var noDiscount = store.orders(tenant, 0, 20, orderDiscountCriteria(false, "discountAmount", "desc"));
        assertThat(noDiscount.total()).isEqualTo(1);
        assertThat(noDiscount.items().getFirst().orderNo()).isEqualTo("SORT-C");
        assertThat(noDiscount.totals().get("discountAmount")).isEqualByComparingTo("0");
        assertThat(store.orders(tenant, 0, 20, orderDiscountCriteria(null, null, null)).total()).isEqualTo(3);
    }

    private OrderCriteria orderDiscountCriteria(Boolean hasDiscount, String sort, String direction) {
        return new OrderCriteria(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, hasDiscount, sort, direction, null, null, null, null);
    }

    @Test
    void orderAmountsUseLinePriceTimesQuantityAndWeightedDiscountAcrossAllFilteredOrders() {
        String tenant = UUID.randomUUID().toString();
        long first = order(tenant, "METRIC-1", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 90, 0);
        long second = order(tenant, "METRIC-2", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 240, 0);
        insertLine(tenant, first, 1, "商品一", "60");
        insertLine(tenant, first, 2, "商品二", "40");
        insertLine(tenant, second, 1, "商品三", "300");
        jdbc.update("UPDATE order_sales_order_line SET unit_price=12.5,quantity=3.2 WHERE tenant_id=? AND order_id=? AND line_no=2", tenant, first);
        // 故意让来源头金额、明细金额与单价乘数量不一致，确保使用指定公式。
        jdbc.update("UPDATE order_sales_order SET original_amount=999,paid_amount=20,unpaid_amount=payable_amount-20 WHERE tenant_id=?", tenant);
        jdbc.update("UPDATE order_sales_order_line SET line_amount=1 WHERE tenant_id=?", tenant);
        insertPayment(tenant, "METRIC-P1", first, "2026-09-12T05:00:00Z", 12, "CHECKED", null);
        insertPayment(tenant, "METRIC-P2", first, "2026-09-12T05:00:00Z", 8, "CHECKED", null);
        insertPayment(tenant, "METRIC-P3", first, "2026-09-12T05:00:00Z", 99, "CANCELLED", null);
        var criteria = new OrderCriteria(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        var page = store.orders(tenant, 0, 1, criteria);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(1);
        assertThat(page.totals().get("originalAmount")).isEqualByComparingTo("400");
        assertThat(page.totals().get("payableAmount")).isEqualByComparingTo("330");
        assertThat(page.totals().get("discountAmount")).isEqualByComparingTo("70");
        assertThat(page.totals().get("discountRate")).isEqualByComparingTo("0.175");
        assertThat(page.totals().get("paidAmount")).isEqualByComparingTo("40");
        assertThat(page.totals().get("unpaidAmount")).isEqualByComparingTo("290");
        assertThat(page.totals().get("checkedAmount")).isEqualByComparingTo("20");
        var filtered = store.orders(tenant, 0, 20, new OrderCriteria("METRIC-1", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
        assertThat(filtered.totals().get("originalAmount")).isEqualByComparingTo("100");
        assertThat(filtered.totals().get("discountRate")).isEqualByComparingTo("0.1");
        var item = filtered.items().getFirst();
        assertThat(item.discountAmount()).isEqualByComparingTo("10");
        var json = tools.jackson.databind.json.JsonMapper.builder().build().valueToTree(item);
        assertThat(json.get("discountRate").asDouble()).isEqualTo(0.1);
        // 缺少明细后不能把不完整的合计当成准确订货金额。
        jdbc.update("UPDATE order_sales_order_line SET deleted=1 WHERE tenant_id=? AND order_id=?", tenant, first);
        var missing = store.orders(tenant, 0, 20, criteria);
        assertThat(missing.totals().get("missingLineOrderCount")).isEqualByComparingTo("1");
        assertThat(missing.totals()).doesNotContainKeys("originalAmount", "discountAmount", "discountRate");
        assertThat(missing.items().stream().filter(row -> row.id().equals(first)).findFirst().orElseThrow().originalAmount()).isNull();
        jdbc.update("UPDATE order_sales_order_line SET unit_price=0 WHERE tenant_id=? AND order_id=?", tenant, second);
        var zero = store.orders(tenant, 0, 20, new OrderCriteria("METRIC-2", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
        assertThat(zero.totals().get("originalAmount")).isEqualByComparingTo("0");
        assertThat(zero.totals()).doesNotContainKey("discountRate");
        assertThat(zero.items().getFirst().discountRate()).isNull();
        assertThat(zero.items().getFirst().discountAmount()).isEqualByComparingTo("-240");
    }

    @Test
    void orderAndLineStatisticsAgreeAndDeduplicateEntitiesInsteadOfAmountsOrNames() {
        String tenant = UUID.randomUUID().toString();
        var criteria = new OrderCriteria(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        for (int i = 0; i < 3; i++) {
            long id = order(tenant, "SAME-" + i, i == 2 ? 2L : 1L, "C" + i, "同名客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 80, 0);
            insertLine(tenant, id, 1, "商品A", "60");
            insertLine(tenant, id, 2, "商品B", "40");
        }
        jdbc.update("UPDATE order_sales_order SET paid_amount=30,unpaid_amount=50 WHERE tenant_id=?", tenant);
        var orders = store.orders(tenant, 0, 1, criteria).totals();
        var lines = lineStats(tenant, null).totals();
        assertThat(orders.get("customerCount")).isEqualByComparingTo("2");
        assertThat(lines.get("productCount")).isEqualByComparingTo("1");
        assertThat(lines.get("lineAmount")).isEqualByComparingTo("300");
        assertThat(lines.get("orderAmount")).isEqualByComparingTo("240");
        assertThat(lines.get("discountAmount")).isEqualByComparingTo("60");
        assertThat(lines.get("discountRate")).isEqualByComparingTo("0.2");
        assertThat(lines.get("receivedAmount")).isEqualByComparingTo("90");
        assertThat(lines.get("unpaidAmount")).isEqualByComparingTo("150");
        for (String key : List.of("originalAmount", "payableAmount", "paidAmount", "unpaidAmount", "discountAmount", "discountRate", "customerCount")) {
            assertThat(lines.get(key)).as(key).isEqualByComparingTo(orders.get(key));
        }
        var product = lineStats(tenant, "商品A").totals();
        assertThat(product.get("lineAmount")).isEqualByComparingTo("180");
        assertThat(product.get("orderAmount")).isEqualByComparingTo("144");
        assertThat(product.get("discountAmount")).isEqualByComparingTo("36");
        assertThat(product.get("receivedAmount")).isEqualByComparingTo("54");
        order(tenant, "NO-LINES", 3L, "C3", "未补明细", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 10, 0);
        var incomplete = lineStats(tenant, null).totals();
        assertThat(incomplete.get("orderAmount")).isEqualByComparingTo(store.orders(tenant, 0, 1, criteria).totals().get("payableAmount"));
        assertThat(incomplete).doesNotContainKeys("lineAmount", "discountAmount", "discountRate");
        assertThat(lineStats(tenant, "不存在").totals().get("orderAmount")).isEqualByComparingTo("0");
    }

    @Test
    void productAllocationMatchesTwentyEightyExampleAndPreservesEveryCent() {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant, "DISCOUNT", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 80, 0);
        insertLine(tenant, id, 1, "方便面", "20");
        insertLine(tenant, id, 2, "台呢", "80");
        jdbc.update("UPDATE order_sales_order SET paid_amount=40,unpaid_amount=40 WHERE tenant_id=?", tenant);
        var noodles = lineStats(tenant, "方便面").totals();
        assertThat(noodles.get("lineAmount")).isEqualByComparingTo("20");
        assertThat(noodles.get("orderAmount")).isEqualByComparingTo("16");
        assertThat(noodles.get("discountAmount")).isEqualByComparingTo("4");
        assertThat(noodles.get("discountRate")).isEqualByComparingTo("0.2");
        assertThat(noodles.get("receivedAmount")).isEqualByComparingTo("8");
        assertThat(noodles.get("unpaidAmount")).isEqualByComparingTo("8");
        var cloth = lineStats(tenant, "台呢").totals();
        var all = lineStats(tenant, null).totals();
        for (String key : List.of("lineAmount", "orderAmount", "discountAmount", "receivedAmount", "unpaidAmount")) {
            assertThat(noodles.get(key).add(cloth.get(key))).as(key).isEqualByComparingTo(all.get(key));
        }
        String roundingTenant = UUID.randomUUID().toString();
        long rounded = order(roundingTenant, "ROUND", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 1, 0);
        for (int i = 1; i <= 3; i++) insertLine(roundingTenant, rounded, i, "商品" + i, "1");
        jdbc.update("UPDATE order_sales_order SET paid_amount=0.01,unpaid_amount=0.99 WHERE tenant_id=?", roundingTenant);
        BigDecimal payable = BigDecimal.ZERO, paid = BigDecimal.ZERO, unpaid = BigDecimal.ZERO;
        for (int i = 1; i <= 3; i++) {
            var part = lineStats(roundingTenant, "商品" + i).totals();
            payable = payable.add(part.get("orderAmount"));
            paid = paid.add(part.get("receivedAmount"));
            unpaid = unpaid.add(part.get("unpaidAmount"));
        }
        assertThat(payable).isEqualByComparingTo("1");
        assertThat(paid).isEqualByComparingTo("0.01");
        assertThat(unpaid).isEqualByComparingTo("0.99");
        jdbc.update("UPDATE order_sales_order_line SET unit_price=0 WHERE tenant_id=?", roundingTenant);
        var unknown = lineStats(roundingTenant, "商品1").totals();
        assertThat(unknown.get("unallocatableOrderCount")).isEqualByComparingTo("1");
        assertThat(unknown).doesNotContainKeys("orderAmount", "discountAmount", "discountRate", "receivedAmount", "unpaidAmount");
    }

    @Test
    void discountFiltersAndGlobalSortUseAllocatedLineAmountsBeforePagination() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant, "DIS-A", 1L, "C1", "客户", "HZ", "EMP1", "张三", "2026-09-11T05:00:00Z", 80, 0);
        insertLine(tenant, a, 1, "方便面", "20");
        insertLine(tenant, a, 2, "台呢", "80");
        long b = order(tenant, "DIS-B", 1L, "C1", "客户", "HZ", "EMP1", "张三", "2026-09-12T05:00:00Z", 90, 0);
        insertLine(tenant, b, 1, "台呢", "100");
        long c = order(tenant, "DIS-C", 1L, "C1", "客户", "HZ", "EMP1", "张三", "2026-09-13T05:00:00Z", 100, 0);
        insertLine(tenant, c, 1, "台呢", "100");
        var discounted = discountCriteria(null, true, "discountAmount", "desc");
        var first = store.lines(tenant, 0, 1, discounted);
        var second = store.lines(tenant, 1, 1, discounted);
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.items().getFirst().orderNo()).isEqualTo("DIS-A");
        assertThat(first.items().getFirst().discountAmount()).isEqualByComparingTo("16");
        assertThat(first.items().getFirst().orderAmount()).isEqualByComparingTo("64");
        assertThat(first.items().getFirst().discountRate()).isEqualByComparingTo("0.2");
        assertThat(second.items().getFirst().discountAmount()).isEqualByComparingTo("10");
        assertThat(first.totals().get("discountAmount")).isEqualByComparingTo("30");
        assertThat(first.totals().get("orderAmount")).isEqualByComparingTo("170");
        assertThat(first.totals()).isEqualTo(second.totals());
        var cloth = store.lines(tenant, 0, 20, discountCriteria("台呢", true, "discountRate", "asc"));
        assertThat(cloth.items()).extracting(OrderRegisterLineView::orderNo).containsExactly("DIS-B", "DIS-A");
        assertThat(cloth.totals().get("discountAmount")).isEqualByComparingTo("26");
        assertThat(cloth.totals().get("orderAmount")).isEqualByComparingTo("154");
        assertThat(cloth.totals().get("quantitySum")).isEqualByComparingTo("2");
        var fullPrice = store.lines(tenant, 0, 20, discountCriteria(null, false, "discountRate", "desc"));
        assertThat(fullPrice.items()).extracting(OrderRegisterLineView::orderNo).containsExactly("DIS-C");
        assertThat(fullPrice.totals().get("discountAmount")).isEqualByComparingTo("0");
        assertThat(store.lines(tenant, 0, 20, discountCriteria(null, null, "discountAmount", "asc")).items())
                .extracting(OrderRegisterLineView::discountAmount)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(new BigDecimal("0"), new BigDecimal("4"), new BigDecimal("10"), new BigDecimal("16"));
    }

    @Test
    void zeroGrossHasNoInventedDiscountAndRoundingRemainsStableUnderDiscountFilter() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant, "ROUND", 1L, "C1", "客户", "HZ", "EMP1", "张三", "2026-09-11T05:00:00Z", 2, 0);
        insertLine(tenant, a, 1, "一", "1"); insertLine(tenant, a, 2, "二", "1"); insertLine(tenant, a, 3, "三", "1");
        var result = store.lines(tenant, 0, 20, discountCriteria(null, true, "discountAmount", "desc"));
        assertThat(result.items().stream().map(OrderRegisterLineView::discountAmount).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("1");
        assertThat(result.totals().get("discountAmount")).isEqualByComparingTo("1");
        jdbc.update("UPDATE order_sales_order_line SET unit_price=0 WHERE tenant_id=?", tenant);
        var unknown = store.lines(tenant, 0, 20, discountCriteria(null, null, "discountRate", "desc"));
        assertThat(unknown.items()).allSatisfy(row -> {
            assertThat(row.orderAmount()).isNull(); assertThat(row.discountAmount()).isNull(); assertThat(row.discountRate()).isNull();
        });
        assertThat(store.lines(tenant, 0, 20, discountCriteria(null, true, null, null)).total()).isZero();
        assertThat(store.lines(tenant, 0, 20, discountCriteria(null, false, null, null)).total()).isZero();
    }

    private static LineCriteria discountCriteria(String product, Boolean discounted, String sort, String direction) {
        return new LineCriteria(null, null, null, null, null, null, null, null, null, null, product, null, null, null, discounted, sort, direction, null, null, null, null, null);
    }

    @Test
    void linePaymentStatusMatchesOrderAndFiltersRowsAndTotals() {
        String tenant = UUID.randomUUID().toString();
        for (String status : List.of("UNPAID", "PARTIAL_PAID", "PAID")) {
            long id = order(tenant, "SO-STATUS-" + status, 1L, "C-1", "状态客户", "HZ", "EMP-1", "张三",
                    "2026-09-11T05:00:00Z", 100, 0);
            jdbc.update("UPDATE order_sales_order SET payment_status_code=? WHERE tenant_id=? AND id=?", status, tenant, id);
            insertLine(tenant, id, 1, "商品一", "60");
            insertLine(tenant, id, 2, "商品二", "40");
        }
        for (String status : List.of("UNPAID", "PARTIAL_PAID", "PAID")) {
            var page = store.lines(tenant, 0, 50, new LineCriteria(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, status, null, null, null, null, null, null, null, null));
            assertThat(page.total()).isEqualTo(2);
            assertThat(page.items()).extracting(OrderRegisterLineView::paymentStatusCode).containsOnly(status);
            assertThat(page.items()).extracting(OrderRegisterLineView::orderNo).containsOnly("SO-STATUS-" + status);
            assertThat(page.totals().get("lineAmount")).isEqualByComparingTo("100");
            assertThat(page.totals().get("orderAmount")).isEqualByComparingTo("100");
        }
        assertThat(lineStats(tenant, null).total()).isEqualTo(6);
    }

    private static OrderRegisterPage<OrderRegisterLineView> lineStats(
            String tenant, String productKeyword) {
        return store.lines(
                tenant,
                0,
                50,
                new LineCriteria(
                        null, null, null, null, null, null, null, null, null, null,
                        productKeyword, null, null, null, null, null, null, null, null, null, null, null));
    }

    private static Map<String, BigDecimal> lineTotals(String tenant, String productKeyword) {
        return store.lines(
                        tenant,
                        0,
                        50,
                        new LineCriteria(
                                null, null, null, null, null, null, null, null, null, null,
                                productKeyword, null, null, null, null, null, null, null, null, null, null, null))
                .totals();
    }

    @Test
    void paymentProductAllocationKeepsPaymentGrainAndFullOrderDenominator() {
        String tenant = UUID.randomUUID().toString();
        long orderId = order(tenant, "ALLOC-1", 1L, "C1", "分摊客户", "HZ", "E1", "业务员",
                "2026-09-01T00:00:00Z", 80, 0);
        jdbc.update("UPDATE order_sales_order SET paid_amount=70,unpaid_amount=10 WHERE tenant_id=? AND id=?",tenant,orderId);
        allocationLine(tenant, orderId, 1, 101, "20");
        allocationLine(tenant, orderId, 2, 102, "80");
        insertPayment(tenant, "A-P1", orderId, "2026-09-02T00:00:00Z", 50, "CHECKED", null);
        insertPayment(tenant, "A-P2", orderId, "2026-09-03T00:00:00Z", 20, "RECEIVED", null);
        var criteria = allocationCriteria(List.of(101L), null);
        var page = store.payments(tenant, 0, 1, criteria);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).paidAmount()).isEqualByComparingTo("20");
        assertThat(page.items().get(0).allocatedPaymentAmount()).isEqualByComparingTo("4");
        assertThat(page.items().get(0).productAllocations()).hasSize(2);
        assertThat(page.totals().get("receivedAmount")).isEqualByComparingTo("14");
        assertThat(page.totals().get("checkedAmount")).isEqualByComparingTo("10");
        assertThat(page.totals().get("relatedOrderAmount")).isEqualByComparingTo("16");
        assertThat(page.totals().get("unpaidAmount")).isEqualByComparingTo("2");
        assertThat(page.totals().get("customerCount")).isEqualByComparingTo("1");
        assertThat(page.totals().get("quantitySum")).isEqualByComparingTo("1");
        var dated = store.payments(tenant, 0, 20, allocationCriteria(List.of(101L), Instant.parse("2026-09-03T00:00:00Z")));
        assertThat(dated.total()).isEqualTo(1);
        assertThat(dated.totals().get("receivedAmount")).isEqualByComparingTo("10");
        assertThat(dated.totals().get("unpaidAmount")).isEqualByComparingTo("2");
        var both = store.payments(tenant, 0, 20, allocationCriteria(List.of(101L,102L), null));
        assertThat(both.total()).isEqualTo(2);
        assertThat(both.totals().get("receivedAmount")).isEqualByComparingTo("70");
        assertThat(both.totals().get("quantitySum")).isEqualByComparingTo("2");
        assertThat(dated.totals().get("quantitySum")).isEqualByComparingTo("1");
        assertThat(store.payments(tenant,0,1,allocationCriteria(null,null)).totals().get("quantitySum")).isEqualByComparingTo("2");
        assertThat(store.payments(tenant,0,20,allocationCriteria(List.of(0L),null)).totals().get("quantitySum")).isZero();
        assertThat(both.totals().get("relatedOrderAmount")).isEqualByComparingTo("80");
        assertThat(store.payments(tenant,0,20,allocationCriteria(List.of(0L),null)).total()).isZero();
        assertThat(store.payments(UUID.randomUUID().toString(),0,20,criteria).total()).isZero();
        jdbc.update("UPDATE order_sales_order_line SET quantity=2.5,unit_price=8 WHERE tenant_id=? AND product_id=101",tenant);
        assertThat(store.payments(tenant,0,1,criteria).totals().get("quantitySum")).isEqualByComparingTo("2.5");
        jdbc.update("UPDATE order_sales_order_line SET deleted=1 WHERE tenant_id=? AND product_id=102",tenant);
        assertThat(store.payments(tenant,0,1,allocationCriteria(null,null)).totals().get("quantitySum")).isEqualByComparingTo("2.5");
    }

    @Test
    void paymentAllocationAbsorbsCentsAndReportsZeroWeight() {
        String tenant = UUID.randomUUID().toString();
        long orderId = order(tenant, "ALLOC-CENTS", 1L, "C1", "分币客户", "HZ", "E1", "业务员",
                "2026-09-01T00:00:00Z", 1, 0);
        for (int i=1; i<=3; i++) allocationLine(tenant, orderId, i, 200+i, "1");
        insertPayment(tenant,"CENT-P",orderId,"2026-09-02T00:00:00Z",1,"CHECKED",null);
        var page=store.payments(tenant,0,20,allocationCriteria(List.of(201L,202L,203L),null));
        assertThat(page.items().get(0).productAllocations()).extracting(v -> v.allocatedAmount().toPlainString())
                .containsExactly("0.33","0.34","0.33");
        assertThat(page.totals().get("receivedAmount")).isEqualByComparingTo("1");
        var middle=store.payments(tenant,0,20,allocationCriteria(List.of(202L),null));
        assertThat(middle.totals().get("receivedAmount")).isEqualByComparingTo("0.34");
        jdbc.update("UPDATE order_sales_order_line SET unit_price=0 WHERE tenant_id=?",tenant);
        var zero=store.payments(tenant,0,20,allocationCriteria(List.of(202L),null));
        assertThat(zero.items().get(0).allocatedPaymentAmount()).isNull();
        assertThat(zero.totals().get("unallocatedCount")).isEqualByComparingTo("1");
        assertThat(zero.totals().get("receivedAmount")).isEqualByComparingTo("0");
    }

    @Test
    void variantFiltersUseWholeOrderDenominatorForLinesPaymentsAndTotals() {
        String tenant=UUID.randomUUID().toString();
        long id=order(tenant,"SKU-ORDER",1L,"C1","规格客户","HZ","EMP-1","张三","2026-09-01T00:00:00Z",80,0);
        allocationLine(tenant,id,1,101,"20");
        allocationLine(tenant,id,2,101,"30");
        allocationLine(tenant,id,3,102,"50");
        jdbc.update("UPDATE order_sales_order_line SET product_variant_id=1000+line_no,sku_code_snapshot=CONCAT('SKU',line_no),specification_snapshot=CONCAT('规格',line_no) WHERE tenant_id=?",tenant);
        insertPayment(tenant,"SKU-PAY",id,"2026-09-02T00:00:00Z",50,"CHECKED",null);
        var lines=store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,List.of(101L),null,null,null,null,1001L, null, null, null, null));
        assertThat(lines.total()).isEqualTo(1);
        assertThat(lines.totals().get("lineAmount")).isEqualByComparingTo("20");
        assertThat(lines.items().getFirst().orderAmount()).isEqualByComparingTo("16");
        var payments=store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,List.of(101L),1001L, null, null));
        assertThat(payments.total()).isEqualTo(1);
        assertThat(payments.totals().get("receivedAmount")).isEqualByComparingTo("10");
        assertThat(payments.totals().get("quantitySum")).isEqualByComparingTo("1");
        assertThat(payments.items().getFirst().productAllocations()).filteredOn(v -> v.matched()).hasSize(1);
        assertThat(payments.items().getFirst().productAllocations().getFirst().specification()).isEqualTo("规格1");
        assertThat(store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,List.of(102L),1001L, null, null)).total()).isZero();
    }

    @Test
    void multiVariantsPreserveAllocationDenominatorAndSameLineMatching() {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant, "MULTI-VARIANT", 1L, "C1", "多规格客户", "HZ", "EMP-1", "张三", "2026-09-01T00:00:00Z", 80, 0);
        jdbc.update("UPDATE order_sales_order SET paid_amount=50,unpaid_amount=30 WHERE id=?", id);
        allocationLine(tenant, id, 1, 101, "20");
        allocationLine(tenant, id, 2, 101, "30");
        allocationLine(tenant, id, 3, 102, "50");
        jdbc.update("UPDATE order_sales_order_line SET product_variant_id=1000+line_no WHERE order_id=?", id);
        insertPayment(tenant, "MULTI-PAY", id, "2026-09-02T00:00:00Z", 50, "CHECKED", null);
        var lines = store.lines(tenant, 0, 20, new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,
                List.of(101L,102L),null,null,null,null,null,List.of(1001L,1003L),null,null, null));
        assertThat(lines.total()).isEqualTo(2);
        assertThat(lines.totals().get("lineAmount")).isEqualByComparingTo("70");
        assertThat(lines.totals().get("orderAmount")).isEqualByComparingTo("56");
        assertThat(lines.totals().get("receivedAmount")).isEqualByComparingTo("35");
        var payments = store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                List.of(101L,102L),null,List.of(1001L,1003L), null));
        assertThat(payments.total()).isEqualTo(1);
        assertThat(payments.totals().get("receivedAmount")).isEqualByComparingTo("35");
        assertThat(payments.totals().get("quantitySum")).isEqualByComparingTo("2");
        assertThat(payments.items().getFirst().productAllocations()).filteredOn(v -> v.matched()).hasSize(2);
        assertThat(store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,
                List.of(102L),null,null,null,null,null,List.of(1001L,1002L),null,null, null)).total()).isZero();
        assertThat(store.payments(tenant,0,20,new PaymentCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                List.of(102L),null,List.of(1001L,1002L), null)).total()).isZero();
    }

    @Test
    void lineReceiptDateMatchesAnyValidPaymentAndSeparatesPeriodFromLifetime() {
        String tenant = UUID.randomUUID().toString();
        long partial = order(tenant, "DATE-PARTIAL",1L,"C1","日期客户","HZ","EMP-1","张三","2026-08-01T00:00:00Z",100,0);
        long paid = order(tenant, "DATE-PAID",1L,"C1","日期客户","HZ","EMP-1","张三","2026-08-01T00:00:00Z",60,0);
        long unpaid = order(tenant, "DATE-UNPAID",1L,"C1","日期客户","HZ","EMP-1","张三","2026-08-01T00:00:00Z",30,0);
        order(tenant, "DATE-NO-LINES",1L,"C1","无明细客户","HZ","EMP-1","张三","2026-08-01T00:00:00Z",500,0);
        insertLine(tenant, partial, 1, "部分收款商品", "100");
        insertLine(tenant, paid, 1, "已收款商品", "60");
        insertLine(tenant, unpaid, 1, "未收款商品", "30");
        jdbc.update("UPDATE order_sales_order SET paid_amount=40,unpaid_amount=60,payment_status_code='PARTIAL_PAID' WHERE id=?",partial);
        jdbc.update("UPDATE order_sales_order SET paid_amount=60,unpaid_amount=0,payment_status_code='PAID' WHERE id=?",paid);
        insertPayment(tenant,"DATE-OLD",partial,"2026-08-17T16:00:00Z",20,"CHECKED",null);
        insertPayment(tenant,"DATE-LATEST",partial,"2026-09-01T16:00:00Z",20,"RECEIVED",null);
        insertPayment(tenant,"DATE-PAID-ONE",paid,"2026-09-02T16:00:00Z",60,"CHECKED",null);
        insertPayment(tenant,"DATE-CANCELLED",partial,"2026-09-10T00:00:00Z",99,"CANCELLED",null);
        insertPayment(tenant,"DATE-PENDING",partial,"2026-09-11T00:00:00Z",99,"PENDING",null);
        insertPayment(tenant,"DATE-ZERO",partial,"2026-09-12T00:00:00Z",0,"RECEIVED",null);
        insertPayment(tenant,"DATE-DELETED",partial,"2026-09-13T00:00:00Z",99,"CHECKED",null);
        jdbc.update("UPDATE order_payment_record SET deleted=1 WHERE tenant_id=? AND payment_no='DATE-DELETED'",tenant);
        // The same order ID in another tenant must not influence the date.
        insertPayment(UUID.randomUUID().toString(),"DATE-OTHER-TENANT",partial,"2026-09-14T00:00:00Z",99,"RECEIVED",null);
        var orderPage = store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,"paymentTime","asc",null,null,null,null));
        assertThat(orderPage.items()).filteredOn(v -> v.id().equals(partial)).allSatisfy(v -> assertThat(v.paymentTime()).isEqualTo(Instant.parse("2026-09-01T16:00:00Z")));
        assertThat(orderPage.items()).filteredOn(v -> v.id().equals(unpaid)).allSatisfy(v -> assertThat(v.paymentTime()).isNull());
        var orderDay = store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
                Instant.parse("2026-09-01T16:00:00Z"),Instant.parse("2026-09-02T16:00:00Z"),null));
        assertThat(orderDay.items()).extracting(v -> v.id()).containsExactly(partial);
        assertThat(orderDay.totals().get("paidAmount")).isEqualByComparingTo("40");
        assertThat(orderDay.totals().get("payableAmount")).isEqualByComparingTo("100");
        var all = store.lines(tenant,0,20,linesWithReceiptRange(null,null));
        assertThat(all.items()).filteredOn(v -> v.orderId().equals(partial)).extracting(OrderRegisterLineView::paymentTime)
                .containsExactly(Instant.parse("2026-09-01T16:00:00Z"));
        assertThat(all.items()).filteredOn(v -> v.orderId().equals(paid)).extracting(OrderRegisterLineView::paymentTime)
                .containsExactly(Instant.parse("2026-09-02T16:00:00Z"));
        assertThat(all.items()).filteredOn(v -> v.orderId().equals(unpaid)).allSatisfy(v -> assertThat(v.paymentTime()).isNull());
        var day = store.lines(tenant,0,20,linesWithReceiptRange(Instant.parse("2026-09-01T16:00:00Z"),Instant.parse("2026-09-02T16:00:00Z")));
        assertThat(day.items()).extracting(OrderRegisterLineView::orderId).containsExactly(partial);
        assertThat(day.totals().get("orderAmount")).isEqualByComparingTo("100");
        assertThat(day.totals().get("receivedAmount")).isEqualByComparingTo("40");
        assertThat(day.totals().get("missingLineOrderCount")).isZero();
        var old = store.lines(tenant,0,20,linesWithReceiptRange(Instant.parse("2026-08-01T00:00:00Z"),Instant.parse("2026-09-01T16:00:00Z")));
        assertThat(old.total()).isOne();
        assertThat(old.items().getFirst().paymentTime()).isEqualTo(Instant.parse("2026-08-17T16:00:00Z"));
        assertThat(old.totals().get("orderAmount")).isEqualByComparingTo("100");
        assertThat(old.totals().get("periodConfirmedAmount")).isEqualByComparingTo("20");
        assertThat(old.totals().get("periodPendingAmount")).isZero();
        assertThat(orderDay.totals().get("periodReceiptAmount")).isEqualByComparingTo("20");
        assertThat(orderDay.totals().get("periodConfirmedAmount")).isZero();
        assertThat(orderDay.totals().get("periodPendingAmount")).isEqualByComparingTo("20");
    }

    @Test
    void missingHistoricalDepartmentsDoNotUseCurrentEmployeeDepartment() {
        String tenant = UUID.randomUUID().toString();
        long a = order(tenant,"DEPT-A",1L,"C1","部门甲","HZ","E1","张三","2026-09-01T00:00:00Z",100,0);
        long b = order(tenant,"DEPT-B",2L,"C2","部门乙","HZ","E2","李四","2026-09-01T00:00:00Z",200,0);
        insertLine(tenant,a,1,"商品甲","100"); insertLine(tenant,b,1,"商品乙","200");
        insertPayment(tenant,"DEPT-P-A",a,"2026-09-02T00:00:00Z",40,"RECEIVED",null);
        insertPayment(tenant,"DEPT-P-B",b,"2026-09-02T00:00:00Z",60,"RECEIVED",null);
        var ids = java.util.Set.of(7L);
        var codes = java.util.Set.of("E1");
        var oc = new OrderCriteria(null,null,null,null,null,null,ids,null,null,null,null,null,null,null,null,null,null,null,null,null,null,codes);
        var lc = new LineCriteria(null,null,null,null,null,null,ids,null,null,null,null,null,null,null,null,null,null,null,null,null,null,codes);
        var pc = new PaymentCriteria(null,null,null,null,null,null,ids,null,null,null,null,null,null,null,null,null,null,null,null,null,null,codes);
        var orders=store.orders(tenant,0,20,oc); var lines=store.lines(tenant,0,20,lc); var payments=store.payments(tenant,0,20,pc);
        assertThat(orders.total()).isZero(); assertThat(lines.total()).isZero(); assertThat(payments.total()).isZero();
        assertThat(orders.totals().get("payableAmount")).isZero();
        assertThat(lines.totals().get("orderAmount")).isZero();
        assertThat(payments.totals().get("receivedAmount")).isZero();
        var restricted = org.mockito.Mockito.mock(OrderDataScope.class);
        org.mockito.Mockito.when(restricted.registerPredicate(org.mockito.ArgumentMatchers.any())).thenReturn(new OrderDataScope.Predicate("o.owner_employee_code=?",List.of("E2")));
        var scoped = new JdbcOrderRegisterStore(jdbc,restricted);
        assertThat(scoped.orders(tenant,0,20,oc).total()).isZero();
        assertThat(scoped.lines(tenant,0,20,lc).total()).isZero();
        assertThat(scoped.payments(tenant,0,20,pc).total()).isZero();
        assertThat(store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,ids,null,null,null,null,null,null,null,null,null,null,null,null,null,null,java.util.Set.of())).total()).isZero();
    }

    private static LineCriteria linesWithReceiptRange(Instant from, Instant to) {
        return new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,from,to, null);
    }

    @Test
    void settledMonthFiltersWholeOrdersAndKeepsFullModelQuantity() {
        String tenant = UUID.randomUUID().toString();
        long settled = order(tenant,"SETTLED-AUG",1L,"C1","结清客户","HZ","EMP-1","张三","2026-08-10T00:00:00Z",5000,0);
        long partial = order(tenant,"PARTIAL-SEP",1L,"C1","未结清客户","HZ","EMP-1","张三","2026-09-10T00:00:00Z",6000,0);
        allocationLine(tenant,settled,1,101,"3000");
        allocationLine(tenant,settled,2,201,"2000");
        allocationLine(tenant,partial,1,101,"6000");
        jdbc.update("UPDATE order_sales_order_line SET quantity=10,unit_price=300,product_variant_id=1001,unit_code='张' WHERE order_id=? AND line_no=1",settled);
        jdbc.update("UPDATE order_sales_order SET paid_amount=5000,unpaid_amount=0,payment_status_code='PAID' WHERE id=?",settled);
        jdbc.update("UPDATE order_sales_order SET paid_amount=4000,unpaid_amount=2000,payment_status_code='PARTIAL_PAID' WHERE id=?",partial);
        insertPayment(tenant,"SETTLED-FIRST",settled,"2026-08-15T00:00:00Z",2000,"CHECKED",null);
        insertPayment(tenant,"SETTLED-LAST",settled,"2026-09-05T00:00:00Z",3000,"RECEIVED",null);
        insertPayment(tenant,"STILL-PARTIAL",partial,"2026-09-20T00:00:00Z",4000,"RECEIVED",null);
        var from=Instant.parse("2026-08-31T16:00:00Z");
        var to=Instant.parse("2026-09-30T16:00:00Z");
        var all=store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,"PAID",null,null,null,null,null,from,to, null));
        assertThat(all.total()).isEqualTo(2);
        assertThat(all.items()).allSatisfy(line -> {
            assertThat(line.orderId()).isEqualTo(settled);
            assertThat(line.paymentStatusCode()).isEqualTo("PAID");
            assertThat(line.paymentTime()).isEqualTo(Instant.parse("2026-09-05T00:00:00Z"));
        });
        assertThat(all.totals().get("orderAmount")).isEqualByComparingTo("5000");
        assertThat(all.totals().get("receivedAmount")).isEqualByComparingTo("5000");
        var cloth=store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,List.of(101L),"PAID",null,null,null,null,List.of(1001L),from,to, null));
        assertThat(cloth.total()).isEqualTo(1);
        assertThat(cloth.totals().get("quantitySum")).isEqualByComparingTo("10");
        assertThat(cloth.totals().get("orderAmount")).isEqualByComparingTo("3000");
        assertThat(cloth.items().getFirst().quantity()).isEqualByComparingTo("10");
    }

    @Test
    void monthlyPerformanceUsesPaymentMonthAndMonthEndBalancesWithoutDuplication() {
        String tenant=UUID.randomUUID().toString();
        long april=order(tenant,"MONTH-APR",1L,"C1","月报客户","OLD","EMP-OLD","原销售","2026-03-31T16:00:00Z",100,0);
        jdbc.update("UPDATE order_sales_order SET paid_amount=100,unpaid_amount=0 WHERE id=?",april);
        jdbc.update("INSERT INTO order_attribution_snapshot(tenant_id,order_id,state,employee_code,employee_name,department_id,department_name,department_path,region_code,region_path,source_version,customer_revision,employee_revision,organization_version,resolved_at,frozen_at,revision) VALUES(?,?,'FROZEN','EMP-1','张三',11,'杭州','[]','HZ','[]','v1',1,1,1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),1)",tenant,april);
        insertPayment(tenant,"MONTH-P1",april,"2026-04-30T16:00:00Z",40,"CHECKED",null);
        insertPayment(tenant,"MONTH-P2",april,"2026-05-15T00:00:00Z",60,"RECEIVED",null);
        long may=order(tenant,"MONTH-MAY",1L,"C1","月报客户","HZ","EMP-1","张三","2026-04-30T16:00:00Z",20,0);
        jdbc.update("UPDATE order_sales_order SET paid_amount=20,unpaid_amount=0 WHERE id=?",may);
        insertPayment(tenant,"MONTH-P3",may,"2026-05-15T00:00:00Z",20,"RECEIVED",null);
        insertPayment(tenant,"MONTH-PENDING",may,"2026-04-15T00:00:00Z",999,"PENDING",null);
        insertPayment(tenant,"MONTH-CANCELLED",may,"2026-04-15T00:00:00Z",999,"CANCELLED",null);
        order(tenant,"MONTH-OTHER-CITY",1L,"C1","月报客户","BJ","EMP-1","张三","2026-04-15T00:00:00Z",15,0);
        order(tenant,"MONTH-OTHER-SALES",1L,"C1","月报客户","HZ","EMP-2","李四","2026-04-15T00:00:00Z",20,0);
        order(tenant,"MONTH-UNKNOWN",1L,"C1","未归属客户",null,null,null,"2026-04-15T00:00:00Z",10,0);
        long cancelled=order(tenant,"MONTH-CANCEL",1L,"C1","取消客户","HZ","EMP-1","张三","2026-04-15T00:00:00Z",100,0);
        jdbc.update("UPDATE order_sales_order SET order_status_code='CANCELLED' WHERE id=?",cancelled);
        order(tenant,"MONTH-DELETED",1L,"C1","删除客户","HZ","EMP-1","张三","2026-04-15T00:00:00Z",100,1);
        order(tenant,"MONTH-ZERO",1L,"C1","零金额客户","HZ","EMP-1","张三","2026-04-15T00:00:00Z",0,0);
        order(tenant,"MONTH-OUTSIDE",1L,"C1","范围外","HZ","EMP-1","张三","2026-09-30T16:00:00Z",100,0);
        var from=Instant.parse("2026-03-31T16:00:00Z");
        var to=Instant.parse("2026-09-30T16:00:00Z");
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='EMP-1',payment_owner_name='张三',payment_owner_evidence='CRM主责历史#1',payment_owner_region_code='HZ' WHERE tenant_id=?",tenant);
        var rows=store.monthlyPerformance(tenant,from,to);
        assertThat(rows).isNotEmpty();
        var row=rows.stream().filter(v -> "2026-04".equals(v.month()) && "HZ".equals(v.regionCode()) && "EMP-1".equals(v.employeeCode())).findFirst().orElseThrow();
        assertThat(row.transactionAmount()).isEqualByComparingTo("100");
        assertThat(row.receivedAmount()).isEqualByComparingTo("0");
        assertThat(rows.stream().filter(v->"2026-04".equals(v.month())).map(v->v.unpaidAmount()).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("145");
        var mayRow=rows.stream().filter(v -> "2026-05".equals(v.month()) && "HZ".equals(v.regionCode()) && "EMP-1".equals(v.employeeCode())).findFirst().orElseThrow();
        assertThat(mayRow.transactionAmount()).isEqualByComparingTo("20");
        assertThat(mayRow.receivedAmount()).isEqualByComparingTo("120");
        assertThat(mayRow.unpaidAmount()).isZero();
        var mayOnly=store.monthlyPerformance(tenant,Instant.parse("2026-04-30T16:00:00Z"),Instant.parse("2026-05-31T16:00:00Z"));
        assertThat(mayOnly.stream().filter(v -> "HZ".equals(v.regionCode()) && "EMP-1".equals(v.employeeCode())).findFirst().orElseThrow().receivedAmount()).isEqualByComparingTo("120");
        var partial=store.monthlyPerformance(tenant,from,Instant.parse("2026-05-10T00:00:00Z"));
        var partialMay=partial.stream().filter(v -> "2026-05".equals(v.month()) && "HZ".equals(v.regionCode()) && "EMP-1".equals(v.employeeCode())).findFirst().orElseThrow();
        assertThat(partialMay.receivedAmount()).isEqualByComparingTo("40");
        assertThat(partial.stream().filter(v->"2026-05".equals(v.month())).map(v->v.unpaidAmount()).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("125");
        assertThat(rows.stream().map(v -> v.transactionAmount()).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("165");
        assertThat(store.monthlyPerformance(UUID.randomUUID().toString(),from,to)).isEmpty();
        var scope=org.mockito.Mockito.mock(OrderDataScope.class);
        org.mockito.Mockito.when(scope.registerPredicate(org.mockito.ArgumentMatchers.any())).thenReturn(new OrderDataScope.Predicate("o.id=?",List.of(april)));
        org.mockito.Mockito.when(scope.registerPredicate(org.mockito.ArgumentMatchers.eq(
                com.rigour.order.application.service.sales.RegisterPage.PAYMENTS), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new OrderDataScope.Predicate("o.id=?",List.of(april)));
        assertThat(new JdbcOrderRegisterStore(jdbc,scope).monthlyPerformance(tenant,from,to).stream().map(v->v.receivedAmount()).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("100");
    }

    private static PaymentCriteria allocationCriteria(List<Long> products, Instant before) {
        return new PaymentCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,
                null,before,null,null,null,products, null, null, null);
    }

    private static void allocationLine(String tenant,long orderId,int line,long product,String amount) {
        jdbc.update("INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,product_id,product_code_snapshot,"
                + "product_name_snapshot,unit_code,quantity,unit_price,line_amount) VALUES(?,?,?,?,?,?,'BOX',1,?,?)",
                tenant,orderId,line,product,"P"+product,"商品"+product,new BigDecimal(amount),new BigDecimal(amount));
    }

    private static void insertLine(String tenant, long orderId, int lineNo, String productName, String amount) {
        jdbc.update(
                "INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,product_id,product_variant_id,"
                        + " product_code_snapshot,sku_code_snapshot,product_name_snapshot,unit_code,quantity,"
                        + " unit_price,discount_amount,line_amount,revision,created_by,created_time,updated_by,"
                        + " updated_time,deleted) VALUES(?,?,?,1,1,?,?,?,'SET',1,?,0,?,1,"
                        + " 'SYSTEM',UTC_TIMESTAMP(6),'SYSTEM',UTC_TIMESTAMP(6),0)",
                tenant,
                orderId,
                lineNo,
                "P-" + lineNo,
                "SKU-" + lineNo,
                productName,
                amount,
                amount);
    }

    @Test
    void orderNoAndCustomerNameSupportContainsMatch() {
        String tenant = UUID.randomUUID().toString();
        order(tenant, "SO-FUZZY-830871", 1L, "C-1", "极客台球俱乐部", "HZ", "EMP-1", "张三",
                "2026-09-11T05:00:00Z", 10, 0);
        order(tenant, "SO-FUZZY-830872", 1L, "C-1", "其他门店", "HZ", "EMP-1", "张三",
                "2026-09-11T06:00:00Z", 20, 0);
        long orderId = orderId(tenant, "SO-FUZZY-830871");
        insertPayment(tenant, "PAY-FUZZY-1", orderId, "2026-09-12T05:00:00Z", 10, "RECEIVED", null);

        // 订单列表：订单号取中段、客户名称取中段都能命中
        var orderPage =
                store.orders(
                        tenant,
                        0,
                        50,
                        new OrderCriteria(
                                "83087", null, "台球", null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null));
        assertThat(orderPage.items()).extracting(view -> view.orderNo())
                .containsExactly("SO-FUZZY-830871");

        // 明细列表
        jdbc.update(
                "INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,product_id,product_variant_id,"
                        + " product_code_snapshot,sku_code_snapshot,product_name_snapshot,unit_code,quantity,"
                        + " unit_price,discount_amount,line_amount,revision,created_by,created_time,updated_by,"
                        + " updated_time,deleted) VALUES(?,?,1,1,1,'P-1','SKU-1','测试商品','BOX',1,10,0,10,1,"
                        + " 'SYSTEM',UTC_TIMESTAMP(6),'SYSTEM',UTC_TIMESTAMP(6),0)",
                tenant,
                orderId);
        jdbc.update("UPDATE order_sales_order_line SET source_line_id='DHB-LINE-123' WHERE tenant_id=? AND order_id=?", tenant, orderId);
        jdbc.update("UPDATE order_payment_record SET source_record_id=NULL,source_document_no='FR.20260912.001' WHERE tenant_id=? AND payment_no='PAY-FUZZY-1'", tenant);
        var linePage =
                store.lines(
                        tenant,
                        0,
                        50,
                        new LineCriteria(
                                "83087", null, "台球", null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null));
        assertThat(linePage.items()).hasSize(1);
        assertThat(linePage.items().getFirst().sourceLineId()).isEqualTo("DHB-LINE-123");
        assertThat(linePage.items().getFirst().orderNo()).isEqualTo("SO-FUZZY-830871");

        // 回款列表
        var paymentPage =
                store.payments(
                        tenant,
                        0,
                        50,
                        new PaymentCriteria(
                                "83087", null, "台球", null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null));
        assertThat(paymentPage.items()).hasSize(1);
        assertThat(paymentPage.items().getFirst().sourceRecordId()).isEqualTo("FR.20260912.001");
        assertThat(paymentPage.items().getFirst().orderNo()).isEqualTo("SO-FUZZY-830871");
    }

    @Test
    void paymentTotalsDeduplicateMatchingOrdersAndKeepFullLedgerBalance() {
        String tenant = UUID.randomUUID().toString();
        long first = order(tenant, "PAY-METRIC-1", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 100, 0);
        order(tenant, "PAY-METRIC-OTHER", 2L, "C2", "另一客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 999, 0);
        insertPayment(tenant, "MATCH-1", first, "2026-09-12T05:00:00Z", 20, "CHECKED", null);
        insertPayment(tenant, "MATCH-2", first, "2026-09-12T06:00:00Z", 30, "RECEIVED", null);
        insertPayment(tenant, "OLDER", first, "2026-09-11T05:00:00Z", 10, "RECEIVED", null);
        insertPayment(tenant, "MATCH-CANCEL", first, "2026-09-12T07:00:00Z", 88, "CANCELLED", null);
        jdbc.update("UPDATE order_sales_order SET paid_amount=60,unpaid_amount=40 WHERE tenant_id=? AND id=?", tenant, first);
        var page = store.payments(tenant, 0, 1, new PaymentCriteria(
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, Instant.parse("2026-09-12T00:00:00Z"), Instant.parse("2026-09-13T00:00:00Z"), null, null, null, null, null, null, null));
        assertThat(page.items()).hasSize(1);
        assertThat(page.totals().get("relatedOrderAmount")).isEqualByComparingTo("100");
        assertThat(page.totals().get("receivedAmount")).isEqualByComparingTo("50");
        assertThat(page.totals().get("checkedAmount")).isEqualByComparingTo("20");
        assertThat(page.totals().get("unpaidAmount")).isEqualByComparingTo("40");
        assertThat(page.totals().get("customerCount")).isEqualByComparingTo("1");
        assertThat(page.totals().get("quantitySum")).isZero();
    }

    @Test
    void confirmedPaymentFilterIncludesReceivedAndCheckedWithMatchingTotals() {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant, "STATUS-ORDER", 1L, "C1", "客户", "HZ", "E1", "张三", "2026-09-11T05:00:00Z", 100, 0);
        insertPayment(tenant, "STATUS-CHECKED", id, "2026-10-12T05:00:00Z", 20, "CHECKED", null);
        insertPayment(tenant, "STATUS-RECEIVED", id, "2026-10-12T06:00:00Z", 30, "RECEIVED", null);
        insertPayment(tenant, "STATUS-PENDING", id, "2026-10-12T07:00:00Z", 40, "PENDING", null);
        insertPayment(tenant, "STATUS-CANCELLED", id, "2026-10-12T08:00:00Z", 88, "CANCELLED", null);
        insertPayment(tenant, "STATUS-OLD", id, "2026-09-12T05:00:00Z", 10, "RECEIVED", null);
        insertPayment(tenant, "STATUS-DELETED", id, "2026-10-12T09:00:00Z", 99, "CHECKED", null);
        jdbc.update("UPDATE order_payment_record SET deleted=1 WHERE tenant_id=? AND payment_no='STATUS-DELETED'", tenant);
        insertPayment(UUID.randomUUID().toString(), "STATUS-OTHER-TENANT", id, "2026-10-12T10:00:00Z", 999, "CHECKED", null);

        var criteria = new PaymentCriteria(
                null, null, null, null, null, null, null, null, null, null, null, null,
                "CONFIRMED", Instant.parse("2026-09-30T16:00:00Z"), Instant.parse("2026-10-31T16:00:00Z"),
                null, null, null, null, null, null, null);
        var page = store.payments(tenant, 0, 1, criteria);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(1);
        assertThat(page.totals().get("receivedAmount")).isEqualByComparingTo("50");
        assertThat(page.totals().get("checkedAmount")).isEqualByComparingTo("20");
        assertThat(page.totals().get("relatedOrderAmount")).isEqualByComparingTo("100");
        assertThat(store.payments(tenant, 0, 50, criteria).items())
                .extracting(item -> item.paymentNo()).containsExactlyInAnyOrder("STATUS-RECEIVED", "STATUS-CHECKED");
        for (String status : List.of("RECEIVED", "CHECKED", "PENDING", "CANCELLED")) {
            var exact = store.payments(tenant, 0, 50, new PaymentCriteria(
                    null, null, null, null, null, null, null, null, null, null, null, null, status,
                    criteria.paymentTimeFrom(), criteria.paymentTimeTo(), null, null, null, null, null, null, null));
            assertThat(exact.total()).isEqualTo(1);
            assertThat(exact.items().getFirst().paymentStatusCode()).isEqualTo(status);
        }
        assertThat(store.payments(tenant, 0, 50, new PaymentCriteria(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                criteria.paymentTimeFrom(), criteria.paymentTimeTo(), null, null, null, null, null, null, null)).total()).isEqualTo(4);
    }

    private static long orderId(String tenant, String orderNo) {
        Long id =
                jdbc.queryForObject(
                        "SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no=?",
                        Long.class,
                        tenant,
                        orderNo);
        return id == null ? 0L : id;
    }

    private static List<String> orderNumbers(String tenant, Boolean dhbLinked) {
        return store.orders(
                        tenant,
                        0,
                        50,
                        new OrderCriteria(
                                null, null, null, null, null, null, null, null, null, null, null, null,
                                null, dhbLinked, null, null, null, null, null, null, null, null))
                .items()
                .stream()
                .map(view -> view.orderNo())
                .toList();
    }

    private static List<String> orderNumbersWithInvoice(String tenant, String invoiceStatusCode) {
        return store.orders(
                        tenant,
                        0,
                        50,
                        new OrderCriteria(
                                null, null, null, null, null, null, null, null, null, null, null, null,
                                invoiceStatusCode, null, null, null, null, null, null, null, null, null))
                .items()
                .stream()
                .map(view -> view.orderNo())
                .toList();
    }

    private static void invoice(String tenant, long orderId, String orderNo, String status) {
        jdbc.update(
                "INSERT INTO order_invoice(tenant_id,sales_order_id,order_no,status,title_type,title,"
                        + " invoice_type,amount,deleted,created_at,updated_at)"
                        + " VALUES(?,?,?,?,'COMPANY','测试抬头','NORMAL',10,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                tenant,
                orderId,
                orderNo,
                status);
    }

    private static void fixture() {
        long order1 = order("SO-1", 1L, "C-1", "杭州甲客户", "HZ", "EMP-1", "张三", "2026-08-20T02:00:00Z", 100, 0);
        long order2 = order("SO-2", 1L, "C-1", "杭州甲客户", "HZ", "EMP-1", "张三", "2026-09-10T02:00:00Z", 200, 0);
        long order3 = order("SO-3", 2L, "C-2", "北京丙客户", "BJ", "EMP-2", "赵六", "2026-09-12T02:00:00Z", 50, 0);
        long order4 = order("SO-4", 3L, "C-3", "杭州乙客户", null, "EMP-2", null, "2026-09-05T02:00:00Z", 30, 0);
        order("SO-5", 4L, "C-4", "已删除客户", "HZ", "EMP-1", "张三", "2026-09-06T02:00:00Z", 1000, 1);
        long order6 = order("SO-6", 3L, "C-3", "杭州乙客户", "BJ", "EMP-2", "赵六", "2026-09-06T02:00:00Z", 60, 0);
        long order7 = order("SO-7", 5L, "C-5", "超额客户", "HZ", "EMP-1", "张三", "2026-08-01T02:00:00Z", 10, 0);
        jdbc.update(
                "UPDATE order_sales_order SET created_by='SYSTEM' WHERE tenant_id=? AND order_no='SO-2'",
                TENANT);
        jdbc.update(
                "UPDATE order_sales_order SET source_creator_name='   ',created_by=' 王五 ' WHERE tenant_id=? AND order_no='SO-4'",
                TENANT);
        // 快照优先：SO-6 自身写 BJ/EMP-2，冻结快照把它归到 HZ/EMP-1。
        jdbc.update(
                "INSERT INTO order_attribution_snapshot(tenant_id,order_id,state,employee_code,employee_name,"
                        + " department_id,department_name,department_path,region_code,region_path,source_version,"
                        + " customer_revision,employee_revision,organization_version,resolved_at,frozen_at,revision)"
                        + " VALUES(?,?,'FROZEN','EMP-1','张三',11,'杭州一部','[]','HZ','[]','v1',1,1,1,"
                        + " UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),1)",
                TENANT,
                order6);
        payment("PM-1", order1, "2026-09-08T02:00:00Z", 40, "RECEIVED");
        payment("PM-2", order2, "2026-09-11T02:00:00Z", 150, "RECEIVED");
        payment("PM-3", order1, "2026-09-16T02:00:00Z", 10, "PENDING");
        payment("PM-4", order2, "2026-08-01T02:00:00Z", 25, "RECEIVED");
        payment("PM-5", order2, "2026-09-20T02:00:00Z", 5, "RECEIVED");
        payment("PM-6", order7, "2026-09-10T02:00:00Z", 15, "RECEIVED");
        refund("RF-1", order2, "2026-09-12T02:00:00Z", 20, "CONFIRMED");
        refund("RF-2", order1, "2026-09-13T02:00:00Z", 7, "PENDING");

        long covered = order(TENANT_COVERED, "SO-C1", 1L, "C-1", "历史客户", "HZ", "EMP-1", "张三", "2026-08-10T02:00:00Z", 20, 0);
        jdbc.update(
                "INSERT INTO order_financial_event(tenant_id,order_id,source_key,event_type,receivable_delta,"
                        + " received_delta,effective_at,recorded_at,revision) VALUES(?,?,'EV-1','ORDER',20,0,"
                        + " UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),1)",
                TENANT_COVERED,
                covered);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CANCELLED", "DELETED"})
    void inactiveOrdersRemainFilterableButNeverContributeToTotals(String status) {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant, "RETAINED", 1L, "C1", "保留客户", "HZ", "EMP-1", "来源",
                "2026-11-01T00:00:00Z", 100, 0);
        jdbc.update("UPDATE order_sales_order SET order_status_code=?,paid_amount=40,unpaid_amount=60 WHERE id=?",status,id);
        allocationLine(tenant,id,1,101L,"100");
        insertPayment(tenant,"RETAINED-PAY",id,"2026-11-02T00:00:00Z",40,"CHECKED",null);
        var criteria = new OrderCriteria(null,null,null,null,null,null,null,null,null,status,null,null,null,null,null,null,null,null,null,null,null,null);
        var orders = store.orders(tenant,0,20,criteria);
        assertThat(orders.total()).isEqualTo(1);
        assertThat(orders.items().getFirst().orderStatusCode()).isEqualTo(status);
        assertThat(orders.items().getFirst().payableAmount()).isEqualByComparingTo("100");
        for (String amount : List.of("payableAmount","paidAmount","unpaidAmount","checkedAmount","customerCount"))
            assertThat(orders.totals().get(amount)).as(amount).isEqualByComparingTo("0");
        var payments = store.payments(tenant,0,20,allocationCriteria(null,null));
        assertThat(payments.total()).isEqualTo(1);
        assertThat(payments.totals().get("receivedAmount")).isEqualByComparingTo("0");
        assertThat(payments.totals().get("checkedAmount")).isEqualByComparingTo("0");
        assertThat(store.monthlyPerformance(tenant,Instant.parse("2026-11-01T00:00:00Z"),Instant.parse("2026-12-01T00:00:00Z"))).isEmpty();
    }

    private static long order(
            String no,
            long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String employeeCode,
            String creator,
            String orderDate,
            int payable,
            int deleted) {
        return order(TENANT, no, customerId, customerCode, customerName, regionCode, employeeCode, creator, orderDate, payable, deleted);
    }

    private static long order(
            String tenant,
            String no,
            long customerId,
            String customerCode,
            String customerName,
            String regionCode,
            String employeeCode,
            String creator,
            String orderDate,
            int payable,
            int deleted) {
        jdbc.update(
                "INSERT INTO order_sales_order(tenant_id,order_no,customer_id,customer_code_snapshot,"
                        + " customer_name_snapshot,region_code,owner_employee_code,owner_employee_name_snapshot,"
                        + " order_date,payable_amount,source_creator_name,created_by,deleted)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,'双人核对',?)",
                tenant,
                no,
                customerId,
                customerCode,
                customerName,
                regionCode,
                employeeCode,
                employeeCode == null ? null : (employeeCode.equals("EMP-1") ? "张三" : "赵六"),
                Timestamp.from(Instant.parse(orderDate)),
                new BigDecimal(payable),
                creator,
                deleted);
        return jdbc.queryForObject(
                "SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no=?",
                Long.class,
                tenant,
                no);
    }

    @Test
    void checkPaymentWritesTransactionNoAndRejectsDuplicateOrCancelled() {
        // 独立租户：核对用例自带数据，避免影响其它断言共享租户的合计口径。
        String tenant = UUID.randomUUID().toString();
        long orderId =
                order(tenant, "SO-PAY-CHK-1", 1L, "C-1", "核对客户", "HZ", "EMP-1", "张三",
                        "2026-09-11T05:00:00Z", 100, 0);
        insertPayment(tenant, "PAY-CHK-1", orderId, "2026-09-12T05:00:00Z", 60, "RECEIVED", null);
        insertPayment(tenant, "PAY-CHK-2", orderId, "2026-09-12T06:00:00Z", 40, "RECEIVED", "TXN-USED");
        insertPayment(tenant, "PAY-CHK-3", orderId, "2026-09-12T07:00:00Z", 10, "CANCELLED", null);
        long checkedPayment = paymentId(tenant, "PAY-CHK-1");
        long pendingPayment = paymentId(tenant, "PAY-CHK-2");
        long cancelledPayment = paymentId(tenant, "PAY-CHK-3");

        var checked =
                store.checkPayment(
                        tenant, checkedPayment, "TXN-NEW-001",
                        paymentRevision(tenant, checkedPayment), "finance-1",
                        Instant.parse("2026-09-21T03:00:00Z"));
        assertThat(checked.paymentStatusCode()).isEqualTo("CHECKED");
        assertThat(checked.transactionNo()).isEqualTo("TXN-NEW-001");
        assertThat(checked.checkedBy()).isEqualTo("finance-1");
        assertThat(checked.checkedAt()).isEqualTo(Instant.parse("2026-09-21T03:00:00Z"));

        // 已核对：不可重复核对
        assertThatThrownBy(
                        () ->
                                store.checkPayment(
                                        tenant, checkedPayment, "TXN-NEW-002",
                                        paymentRevision(tenant, checkedPayment), "finance-1",
                                        Instant.parse("2026-09-21T04:00:00Z")))
                .hasMessageContaining("已核对");
        // 付款凭证验重：流水号已被其他回款单占用
        assertThatThrownBy(
                        () ->
                                store.checkPayment(
                                        tenant, pendingPayment, "TXN-NEW-001",
                                        paymentRevision(tenant, pendingPayment), "finance-1",
                                        Instant.parse("2026-09-21T04:00:00Z")))
                .hasMessageContaining("交易单号已被其他回款单使用");
        // 已取消：不可核对
        assertThatThrownBy(
                        () ->
                                store.checkPayment(
                                        tenant, cancelledPayment, "TXN-NEW-003",
                                        paymentRevision(tenant, cancelledPayment), "finance-1",
                                        Instant.parse("2026-09-21T04:00:00Z")))
                .hasMessageContaining("已取消");
    }

    @Test
    void checkPaymentRejectsStaleRevisionAndDuplicateTransactionConcurrently() {
        String tenant = UUID.randomUUID().toString();
        long orderId =
                order(tenant, "SO-PAY-RACE-1", 1L, "C-1", "并发客户", "HZ", "EMP-1", "张三",
                        "2026-09-11T05:00:00Z", 300, 0);
        insertPayment(tenant, "PAY-RACE-1", orderId, "2026-09-12T05:00:00Z", 100, "RECEIVED", null);
        insertPayment(tenant, "PAY-RACE-2", orderId, "2026-09-12T06:00:00Z", 100, "RECEIVED", null);
        insertPayment(tenant, "PAY-RACE-3", orderId, "2026-09-12T07:00:00Z", 100, "RECEIVED", null);
        long first = paymentId(tenant, "PAY-RACE-1");
        long second = paymentId(tenant, "PAY-RACE-2");
        long third = paymentId(tenant, "PAY-RACE-3");
        int firstRevision = paymentRevision(tenant, first);

        store.checkPayment(tenant, first, "TXN-RACE-001", firstRevision, "finance-1",
                Instant.parse("2026-09-21T03:00:00Z"));

        // 已核对：重复核对被前置校验拦下，不会覆盖第一次结果
        assertThatThrownBy(
                        () ->
                                store.checkPayment(
                                        tenant, first, "TXN-RACE-002", firstRevision, "finance-2",
                                        Instant.parse("2026-09-21T03:01:00Z")))
                .hasMessageContaining("已核对");
        // 并发场景：两个人同时打开页面，后到的人带的是过期版本，原子更新必须失败
        assertThatThrownBy(
                        () ->
                                store.checkPayment(
                                        tenant, third, "TXN-RACE-003",
                                        paymentRevision(tenant, third) + 5, "finance-2",
                                        Instant.parse("2026-09-21T03:02:00Z")))
                .hasMessageContaining("回款状态已变化");
        // 流水号唯一约束兜底：并发写入同一交易单号时数据库直接拒绝
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE order_payment_record SET transaction_no='TXN-RACE-001'"
                                                + " WHERE tenant_id=? AND id=?",
                                        tenant,
                                        second))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject(
                                "SELECT COUNT(*) FROM order_payment_record"
                                        + " WHERE tenant_id=? AND transaction_no='TXN-RACE-001' AND deleted=0",
                                Long.class,
                                tenant))
                .isEqualTo(1L);
    }

    @Test
    void orderAuditFieldsPreferSourceCreatorAndFallbackToSystem() {
        String tenant = UUID.randomUUID().toString();
        order(tenant, "SO-AUDIT-1", 1L, "C-1", "审计客户", "HZ", "EMP-1", "张三",
                "2026-09-11T05:00:00Z", 50, 0);
        jdbc.update(
                "UPDATE order_sales_order SET source_creator_name='刘鹏昆',"
                        + " source_created_at=?, source_modifier_name='张艺瀚', source_updated_at=?"
                        + " WHERE tenant_id=? AND order_no='SO-AUDIT-1'",
                Timestamp.from(Instant.parse("2026-09-10T02:00:00Z")),
                Timestamp.from(Instant.parse("2026-09-11T02:00:00Z")),
                tenant);
        order(tenant, "SO-AUDIT-2", 1L, "C-1", "审计客户", "HZ", "EMP-1", "张三",
                "2026-09-11T06:00:00Z", 60, 0);
        // 显式清空来源字段：验证无来源时回退本系统记录人（created_by）。
        jdbc.update(
                "UPDATE order_sales_order SET source_creator_name=NULL, source_created_at=NULL"
                        + " WHERE tenant_id=? AND order_no='SO-AUDIT-2'",
                tenant);

        var page =
                store.orders(
                        tenant, 0, 10,
                        new OrderCriteria(null, null, "审计客户", null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));

        assertThat(page.items()).hasSize(2);
        var withSource =
                page.items().stream()
                        .filter(view -> "SO-AUDIT-1".equals(view.orderNo()))
                        .findFirst()
                        .orElseThrow();
        assertThat(withSource.createdBy()).isEqualTo("刘鹏昆");
        assertThat(withSource.createdTime()).isEqualTo(Instant.parse("2026-09-10T02:00:00Z"));
        assertThat(withSource.updatedBy()).isEqualTo("张艺瀚");
        assertThat(withSource.updatedTime()).isEqualTo(Instant.parse("2026-09-11T02:00:00Z"));
        // 无来源的订单回退为本系统记录人（同步落库账号），不显示为空。
        var withoutSource =
                page.items().stream()
                        .filter(view -> "SO-AUDIT-2".equals(view.orderNo()))
                        .findFirst()
                        .orElseThrow();
        assertThat(withoutSource.createdBy()).isEqualTo("双人核对");
    }

    @Test
    void lineRowsExposeSourceAuditAndFallbackToSystemRecorder() {
        // 明细 SQL 必须同时取来源审计与系统记录列，否则行映射会因缺列直接失败。
        String tenant = UUID.randomUUID().toString();
        long withSource =
                order(tenant, "SO-LINE-1", 1L, "C-1", "明细客户", "HZ", "EMP-1", "张三",
                        "2026-09-11T05:00:00Z", 100, 0);
        long withoutSource =
                order(tenant, "SO-LINE-2", 1L, "C-1", "明细客户", "HZ", "EMP-1", "张三",
                        "2026-09-12T05:00:00Z", 50, 0);
        jdbc.update(
                "UPDATE order_sales_order SET source_creator_name=NULL,source_created_at=NULL,"
                        + "updated_by='李四' WHERE tenant_id=? AND order_no='SO-LINE-2'",
                tenant);
        insertLine(tenant, withSource, "P-LINE-1");
        insertLine(tenant, withoutSource, "P-LINE-2");

        var page =
                store.lines(
                        tenant, 0, 10,
                        new com.rigour.order.application.port.out.OrderRegisterStore.LineCriteria(
                                null, null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null));

        assertThat(page.items()).hasSize(2);
        var source =
                page.items().stream()
                        .filter(view -> "SO-LINE-1".equals(view.orderNo()))
                        .findFirst()
                        .orElseThrow();
        assertThat(source.createdBy()).isEqualTo("张三");
        var fallback =
                page.items().stream()
                        .filter(view -> "SO-LINE-2".equals(view.orderNo()))
                        .findFirst()
                        .orElseThrow();
        assertThat(fallback.createdBy()).isEqualTo("双人核对");
        assertThat(fallback.updatedBy()).isEqualTo("李四");
        assertThat(page.totals().get("lineAmount")).isEqualByComparingTo("40");
    }

    private static void insertLine(String tenant, long orderId, String productCode) {
        jdbc.update(
                "INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,product_id,"
                        + " product_code_snapshot,product_name_snapshot,unit_code,quantity,unit_price,"
                        + " line_amount,revision,created_by,created_time,updated_by,updated_time,deleted)"
                        + " VALUES(?,?,1,1,?,?,'BOX',2,10,20,1,'双人核对',UTC_TIMESTAMP(6),"
                        + " '双人核对',UTC_TIMESTAMP(6),0)",
                tenant,
                orderId,
                productCode,
                "明细商品");
    }

    private static int paymentRevision(String tenant, long paymentId) {
        Integer revision =
                jdbc.queryForObject(
                        "SELECT revision FROM order_payment_record WHERE tenant_id=? AND id=?",
                        Integer.class,
                        tenant,
                        paymentId);
        return revision == null ? 0 : revision;
    }

    private static long paymentId(String tenant, String paymentNo) {
        Long id =
                jdbc.queryForObject(
                        "SELECT id FROM order_payment_record WHERE tenant_id=? AND payment_no=?",
                        Long.class,
                        tenant,
                        paymentNo);
        return id == null ? 0L : id;
    }

    private static void insertPayment(
            String tenant,
            String paymentNo,
            long orderId,
            String time,
            int amount,
            String status,
            String transactionNo) {
        jdbc.update(
                "INSERT INTO order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount,"
                        + " payment_status_code,transaction_no) VALUES(?,?,?,?,?,?,?)",
                tenant,
                paymentNo,
                orderId,
                Timestamp.from(Instant.parse(time)),
                new BigDecimal(amount),
                status,
                transactionNo);
    }

    private static void payment(
            String no, long orderId, String time, int amount, String status) {
        jdbc.update(
                "INSERT INTO order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount,"
                        + " payment_status_code) VALUES(?,?,?,?,?,?)",
                TENANT,
                no,
                orderId,
                Timestamp.from(Instant.parse(time)),
                new BigDecimal(amount),
                status);
    }

    private static void refund(
            String no, long orderId, String time, int amount, String status) {
        jdbc.update(
                "INSERT INTO order_refund_record(tenant_id,refund_no,order_id,refund_time,refund_amount,"
                        + " refund_status_code) VALUES(?,?,?,?,?,?)",
                TENANT,
                no,
                orderId,
                Timestamp.from(Instant.parse(time)),
                new BigDecimal(amount),
                status);
    }
    @Test void contentAddressedVoucherDeduplicationPreservesManualLinkAndExcludedContent() {
        String tenant = UUID.randomUUID().toString(); UUID connector = UUID.randomUUID();
        long orderId = order(tenant,"HASH-O",1L,"C1","客户","HZ","E1","业务员","2026-09-01T00:00:00Z",100,0);
        insertPayment(tenant,"HASH-P",orderId,"2026-09-02T00:00:00Z",100,"CHECKED",null);
        long paymentId = paymentId(tenant, "HASH-P");
        String manual = tenant + "/voucher-audit-20261009/" + "a".repeat(64) + ".png";
        String copy = tenant + "/fund-attachments/FP1/" + "a".repeat(64) + ".jpg";
        String excluded = tenant + "/voucher-audit-20261009/" + "b".repeat(64) + ".png";
        jdbc.update("UPDATE order_payment_record SET connector_id=?,source_system_code='DINGHUOBAO',source_record_id='FR1',voucher_keys_json=? WHERE id=?", connector.toString(), "[\"" + manual + "\"]", paymentId);
        jdbc.update("INSERT INTO order_payment_voucher_exclusion(tenant_id,payment_id,voucher_key,reason,operation_id,created_by,created_time) VALUES(?,?,?,'人工移除',?,'tester',UTC_TIMESTAMP())", tenant, paymentId, excluded, UUID.randomUUID().toString());
        var before = store.payments(tenant,0,20,allocationCriteria(null,null));
        var sync = new JdbcOrderHistorySyncStore(jdbc,null,null,null,null);
        sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP1","DH1","CONFIRMED",List.of(copy, tenant + "/fund-attachments/FP1/" + "b".repeat(64) + ".png")));
        assertThat(store.payments(tenant,0,20,allocationCriteria(null,null)).items().getFirst().attachments()).containsExactly(manual);
        sync.receiptVouchers(tenant,"tester",new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(connector,"FR1","FP1","DH1","CANCELLED",List.of()));
        var after = store.payments(tenant,0,20,allocationCriteria(null,null));
        assertThat(after.items().getFirst().attachments()).containsExactly(manual);
        assertThat(after.totals()).isEqualTo(before.totals());
        assertThat(after.items().getFirst().paymentTime()).isEqualTo(before.items().getFirst().paymentTime());
    }

    @Test void pageCacheKeepsExactTotalsSharesThemAcrossPagesAndFollowsCommittedWrites() {
        String tenant=UUID.randomUUID().toString();
        long first=order(tenant,"CACHE-A",1L,"C1","客户甲","HZ","E1","业务员","2026-09-01T00:00:00Z",100,0);
        long second=order(tenant,"CACHE-B",2L,"C2","客户乙","HZ","E1","业务员","2026-09-02T00:00:00Z",200,0);
        insertLine(tenant,first,1,"商品甲","100");
        insertLine(tenant,second,1,"商品乙","200");
        var observed=org.mockito.Mockito.spy(new JdbcTemplate(jdbc.getDataSource()));
        var cached=new JdbcOrderRegisterStore(observed,new OrderDataScope(null,jdbc));
        var values=new java.util.concurrent.ConcurrentHashMap<String,byte[]>();
        var backend=new com.rigour.shared.cache.CacheStore(){
            public java.util.Optional<byte[]> get(String t,String k){return java.util.Optional.ofNullable(values.get(t+k));}
            public void put(String t,String k,byte[] v,java.time.Duration ttl){values.put(t+k,v);}
            public void evict(String t,String k){values.remove(t+k);}
            public boolean tryLock(String t,String k,String token,java.time.Duration ttl){return true;}
            public void unlock(String t,String k,String token){}
        };
        var cache=new com.rigour.shared.cache.QueryCache(backend,
                new com.rigour.order.infrastructure.cache.JdbcCacheVersions(jdbc),
                ()->"verified-test-actor",()->false,null,"order-test",2097152,4);
        org.springframework.test.util.ReflectionTestUtils.setField(cached,"queryCache",cache);
        var tx=new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        var criteria=new OrderCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var page=tx.execute(s->cached.orders(tenant,0,1,criteria));
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.totals().get("payableAmount")).isEqualByComparingTo("300");
        org.mockito.Mockito.clearInvocations(observed);
        var hit=tx.execute(s->cached.orders(tenant,0,1,criteria));
        assertThat(hit).isEqualTo(page);
        org.mockito.Mockito.verifyNoInteractions(observed);
        var next=tx.execute(s->cached.orders(tenant,1,1,criteria));
        assertThat(next.items().getFirst().id()).isNotEqualTo(page.items().getFirst().id());
        assertThat(next.totals()).isEqualTo(page.totals());
        assertThat(org.mockito.Mockito.mockingDetails(observed).getInvocations().stream()
                .filter(call->call.getArguments().length>0&&call.getArguments()[0] instanceof String sql
                        &&(sql.startsWith("SELECT COUNT(*)")||sql.startsWith("SELECT COALESCE(SUM")))).isEmpty();
        tx.executeWithoutResult(s->{
            jdbc.update("UPDATE order_sales_order SET payable_amount=150,unpaid_amount=150 WHERE tenant_id=? AND id=?",tenant,first);
            cache.changed(tenant);
        });
        assertThat(tx.execute(s->cached.orders(tenant,0,1,criteria)).totals().get("payableAmount")).isEqualByComparingTo("350");
    }

    @Test void zeroPayableProjectsNotRequiredWithoutChangingStoredStatusOrTotals() {
        String tenant = UUID.randomUUID().toString();
        long id = order(tenant,"ZERO-O",1L,"C1","客户","HZ","E1","业务员","2026-09-01T00:00:00Z",0,0);
        insertLine(tenant,id,1,"赠品","100");
        jdbc.update("UPDATE order_sales_order SET payment_status_code='UNPAID' WHERE id=?", id);
        var orders = store.orders(tenant,0,20,new OrderCriteria(null,null,null,null,null,null,null,null,null,null,"NOT_REQUIRED",null,null,null,null,null,null,null,null,null,null,null));
        var lines = store.lines(tenant,0,20,new LineCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,"NOT_REQUIRED",null,null,null,null,null,null,null,null));
        assertThat(orders.items()).singleElement().satisfies(o -> assertThat(o.paymentStatusCode()).isEqualTo("NOT_REQUIRED"));
        assertThat(lines.items()).singleElement().satisfies(l -> assertThat(l.paymentStatusCode()).isEqualTo("NOT_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT payment_status_code FROM order_sales_order WHERE id=?",String.class,id)).isEqualTo("UNPAID");
    }

}
