package com.rigour.order;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.api.v1.model.CustomerOrderAttributionView;
import com.rigour.order.application.port.out.OrderAttributionClient;
import com.rigour.order.infrastructure.persistence.repository.*;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.*;
import com.rigour.tenant.iam.client.SupplyAuthorizationClient;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/** 使用真实 MySQL 迁移验证归属冻结、失败回滚、历史部门路径及多角色条件组合。 */
@Testcontainers
@DirtiesContext
@SpringBootTest
@ActiveProfiles("test")
class OrderAttributionAndScopeIntegrationTest {
    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_order")
                    .withUsername("rigour_order_test")
                    .withPassword("rigour_order_test");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", MYSQL::getJdbcUrl);
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        r.add("spring.flyway.enabled", () -> true);
        r.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/bootstrap");
        r.add("spring.flyway.url", MYSQL::getJdbcUrl);
        r.add("spring.flyway.user", MYSQL::getUsername);
        r.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired OrderAttributionWriter writer;
    @Autowired JdbcOrderFulfillmentStore fulfillment;
    @Autowired OrderDataScope scopes;
    @Autowired com.rigour.order.application.port.out.OrderSalesPaymentRecordStore payments;
    @Autowired com.rigour.order.application.port.out.OrderRegisterStore register;
    @Autowired com.rigour.order.application.port.out.OrderParameterStore parameterStore;
    @Autowired com.rigour.order.application.service.sales.OrderSalesOrderService sales;
    @MockitoBean OrderAttributionClient customer;
    @MockitoBean com.rigour.order.application.port.out.HrEmployeeDisplayClient employeeDisplay;
    @Autowired com.rigour.order.application.port.out.OrderAttributionReviewStore attributionReview;
    @MockitoBean com.rigour.order.application.port.out.OrderRepairUnitDictionary units;
    @MockitoBean SupplyAuthorizationClient iam;
    String tenant;
    CallerIdentity actor;
    TransactionTemplate tx;

    @Autowired com.rigour.order.infrastructure.persistence.mapper.OrderCostSourceMapper payrollSource;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"#C21-2", "#DATE2", "#V20261009-2", "#F20261009-2"})
    void historicalSplitPaymentsShareCashSourceWithoutCountingItTwice(String suffix) {
        String connector = UUID.randomUUID().toString();
        String otherConnector = UUID.randomUUID().toString();
        String otherTenant = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO order_sales_order(tenant_id,order_no,order_status_code,order_date,payable_amount)
            VALUES (?,'HISTORY-SPLIT','CONFIRMED','2026-09-01',100)
            """, tenant);
        long order = jdbc.queryForObject("SELECT id FROM order_sales_order WHERE tenant_id=?",
                Long.class, tenant);
        jdbc.update("""
            INSERT INTO order_sync_receipt(tenant_id,connector_id,receipt_no,amount,occurred_at,source_status,checksum,state)
            VALUES (?,?,'FR.SPLIT',100,'2026-09-01','CONFIRMED','local','BASELINE_COVERED'),
                   (?,?,'FR.SPLIT',200,'2026-09-01','CONFIRMED','other','BASELINE_COVERED')
            """, tenant, connector, otherTenant, connector);
        jdbc.update("""
            INSERT INTO order_payment_record(tenant_id,payment_no,order_id,connector_id,source_system_code,
                source_record_id,source_document_no,payment_time,paid_amount,payment_status_code)
            VALUES (?,'PART-1',?,?,'DINGHUOBAO','FR.SPLIT','FR.SPLIT','2026-09-01',60,'CHECKED'),
                   (?,'PART-2',?,?,'DINGHUOBAO','FR.SPLIT',?,'2026-09-01',40,'CHECKED'),
                   (?,'OTHER-CONNECTOR',?,?,'DINGHUOBAO','FR.SPLIT','FR.SPLIT#C21-3','2026-09-01',7,'CHECKED'),
                   (?,'OTHER-SYSTEM',?,?,'LOCAL','FR.SPLIT','FR.SPLIT#C21-4','2026-09-01',3,'CHECKED')
            """, tenant, order, connector, tenant, order, connector, "FR.SPLIT" + suffix,
                tenant, order, otherConnector, tenant, order, connector);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cash_application_v WHERE tenant_id=? AND has_source=1",
                Integer.class, tenant)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class, tenant)).isEqualByComparingTo("110");
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class, otherTenant)).isEqualByComparingTo("200");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_verified_payment_v WHERE tenant_id=?",
                Integer.class, tenant)).isEqualTo(4);

        jdbc.update("UPDATE order_sync_receipt SET state='CANCELLED' WHERE tenant_id=? AND connector_id=?",
                tenant, connector);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cash_application_v WHERE tenant_id=?",
                Integer.class, tenant)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class, tenant)).isEqualByComparingTo("10");
        assertThat(jdbc.queryForObject("SELECT SUM(paid_amount) FROM order_payment_record WHERE tenant_id=?",
                java.math.BigDecimal.class, tenant)).isEqualByComparingTo("110");
    }

    @Test
    void accountingReversalIsNotAnAdditionalCashReceiptAndDoesNotEraseOtherSources() {
        String connector = UUID.randomUUID().toString();
        String otherConnector = UUID.randomUUID().toString();
        String otherTenant = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO order_sync_receipt(tenant_id,connector_id,receipt_no,amount,occurred_at,source_status,checksum,state)
            VALUES (?,?,'FR.REVERSAL',583.20,'2026-09-10','CONFIRMED','r','BASELINE_COVERED'),
                   (?,?,'FR.ORIGINAL',592.80,'2026-09-08','CONFIRMED','a','BASELINE_COVERED'),
                   (?,?,'FR.SPLIT',583.20,'2026-09-08','CONFIRMED','b','BASELINE_COVERED'),
                   (?,?,'FR.REVERSAL',10,'2026-09-10','CONFIRMED','c','BASELINE_COVERED'),
                   (?,?,'FR.REVERSAL',20,'2026-09-10','CONFIRMED','d','BASELINE_COVERED')
            """, tenant,connector,tenant,connector,tenant,connector,tenant,otherConnector,otherTenant,connector);
        var before = jdbc.queryForList("SELECT * FROM order_sync_receipt WHERE tenant_id=?",tenant);
        jdbc.update("""
            INSERT INTO order_fund_document(tenant_id,document_no,connector_id,source_system_code,source_document_no,
                direction_code,business_type_code,amount,document_status_code,occurred_time)
            VALUES (?,'REVERSAL-TEST',?,'DINGHUOBAO','FR.REVERSAL','RECEIPT','REVERSAL',583.20,'CONFIRMED','2026-09-10')
            """,tenant,connector);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class,tenant)).isEqualByComparingTo("1186.00");
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class,otherTenant)).isEqualByComparingTo("20");
        assertThat(jdbc.queryForList("SELECT * FROM order_sync_receipt WHERE tenant_id=?",tenant)).isEqualTo(before);
        jdbc.update("UPDATE order_fund_document SET document_status_code='CANCELLED' WHERE tenant_id=?",tenant);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=?",
                java.math.BigDecimal.class,tenant)).isEqualByComparingTo("1186.00");
    }

    @Test
    void receivableOpeningSubtractsOnlyVerifiedApplicationsThroughBaseline() {
        jdbc.update("""
            INSERT INTO order_sales_order(tenant_id,order_no,order_status_code,order_date,payable_amount)
            VALUES (?,'OPENING','CONFIRMED','2026-09-01',200),
                   (?,'NO-PAYMENT','CONFIRMED','2026-09-01',100),
                   (?,'OVERPAID','CONFIRMED','2026-09-01',100)
            """, tenant, tenant, tenant);
        jdbc.update("""
            INSERT INTO order_history_member(tenant_id,order_id,group_id,baseline_at,opening_paid)
            SELECT tenant_id,id,'test','2026-10-01',100 FROM order_sales_order WHERE tenant_id=?
            """, tenant);
        long order = jdbc.queryForObject(
                "SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no='OPENING'",
                Long.class, tenant);
        jdbc.update("""
            INSERT INTO order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount,payment_status_code)
            VALUES (?,'BEFORE',?,'2026-09-30',20,'CHECKED'),
                   (?,'ON-BASELINE',?,'2026-10-01',40,'CHECKED'),
                   (?,'AFTER',?,'2026-10-02',80,'CHECKED'),
                   (?,'UNVERIFIED',?,'2026-09-29',10,'RECEIVED')
            """, tenant, order, tenant, order, tenant, order, tenant, order);
        jdbc.update("""
            INSERT INTO order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount,payment_status_code)
            SELECT tenant_id,'OVER',id,'2026-09-28',150,'CHECKED'
            FROM order_sales_order WHERE tenant_id=? AND order_no='OVERPAID'
            """, tenant);

        String otherTenant = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO order_history_member(tenant_id,order_id,group_id,baseline_at,opening_paid)
            VALUES (?,?,'test','2026-10-01',70)
            """, otherTenant, order);
        var amounts = jdbc.query("""
            SELECT o.order_no,v.opening_paid FROM order_receivable_opening_v v
            JOIN order_sales_order o ON o.tenant_id=v.tenant_id AND o.id=v.id
            WHERE v.tenant_id=?
            """, rs -> {
                var result = new HashMap<String, java.math.BigDecimal>();
                while (rs.next()) result.put(rs.getString(1), rs.getBigDecimal(2));
                return result;
            }, tenant);
        assertThat(amounts).hasSize(3);
        assertThat(amounts.get("OPENING")).isEqualByComparingTo("40");
        assertThat(amounts.get("NO-PAYMENT")).isEqualByComparingTo("100");
        assertThat(amounts.get("NO-PAYMENT").scale()).isEqualTo(6);
        assertThat(amounts.get("OVERPAID")).isZero();
        assertThat(jdbc.queryForObject("SELECT opening_paid FROM order_receivable_opening_v WHERE tenant_id=?",
                java.math.BigDecimal.class, otherTenant)).isEqualByComparingTo("70");
    }

    @Test
    void contractRevisionsKeepOldTermsAndAcceptExactRetries() {
        var user=UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT",user,UUID.fromString(tenant),user,null,UUID.randomUUID(),1,1,1,Set.of(),Set.of("order:read","order:receivable-plan:write")));
        jdbc.update("INSERT INTO order_sales_order(tenant_id,order_no,order_status_code,order_date,payable_amount) VALUES(?,'TERMS-QA','SUBMITTED','2026-09-01',3000)",tenant);
        long id=jdbc.queryForObject("SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no='TERMS-QA'",Long.class,tenant);
        var service=new com.rigour.order.application.service.sales.ReceivablePlanService(jdbc,mock(OrderDataScope.class));
        var sept=java.time.LocalDate.of(2026,9,1);
        var cmd=new com.rigour.order.application.service.sales.ReceivablePlanService.Command(0,sept,"合同 QA",List.of(
          new com.rigour.order.application.service.sales.ReceivablePlanService.Line(sept.plusDays(13),new java.math.BigDecimal("1000")),
          new com.rigour.order.application.service.sales.ReceivablePlanService.Line(sept.plusMonths(1),new java.math.BigDecimal("2000"))));
        assertThat(service.save(id,cmd).version()).isEqualTo(1);assertThat(service.save(id,cmd).version()).isEqualTo(1);
        var next=new com.rigour.order.application.service.sales.ReceivablePlanService.Command(1,sept.plusDays(5),"补充协议",cmd.lines());
        assertThat(service.save(id,next).version()).isEqualTo(2);assertThatThrownBy(()->service.save(id,cmd)).isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_receivable_installment WHERE tenant_id=? AND order_id=?",Integer.class,tenant,id)).isEqualTo(4);
    }

    @Test
    void partialCashOnlyQualifiesInMonthOfFirstVerifiedFullSettlement() {
        // 订单头统计已收和已核销款，结清业绩只认可已核销的 2,000 + 4,000。
        jdbc.update("""
                INSERT INTO order_sales_order(tenant_id,order_no,owner_employee_code,region_code,source_system_code,
                    order_status_code,order_date,payable_amount,paid_amount,unpaid_amount,payment_status_code)
                VALUES (?,'S-LOCAL','A','HZ','LOCAL','COMPLETED','2026-09-05',6000,10000,0,'PAID')
                """,tenant);
        long id=jdbc.queryForObject("SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no='S-LOCAL'",Long.class,tenant);
        jdbc.update("INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,line_amount) VALUES(?,?,1,3500),(?,?,2,2500)",tenant,id,tenant,id);
        jdbc.update("INSERT INTO order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount,payment_status_code) VALUES(?,'R1',?,'2026-09-15',2000,'CHECKED'),(?,'R3',?,'2026-10-12',4000,'CHECKED'),(?,'UNVERIFIED',?,'2026-09-20',4000,'RECEIVED')",tenant,id,tenant,id,tenant,id);
        var septemberStart = LocalDateTime.parse("2026-08-31T16:00:00");
        var octoberStart = LocalDateTime.parse("2026-09-30T16:00:00");
        var novemberStart = LocalDateTime.parse("2026-10-31T16:00:00");
        var decemberStart = LocalDateTime.parse("2026-11-30T16:00:00");
        var sept=payrollSource.payrollLines(tenant,"A",null,octoberStart);
        assertThat(sept).hasSize(2).allSatisfy(line->{assertThat(line.fullyPaidDate()).isNull();assertThat(line.paidAmount()).isEqualByComparingTo("2000");});
        assertThat(payrollSource.cityCollections(tenant, "HZ", septemberStart, octoberStart)).isEmpty();
        var oct=payrollSource.payrollLines(tenant,"A",null,novemberStart);
        assertThat(oct).hasSize(2).allSatisfy(line -> {
            assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 12));
            assertThat(line.orderAmount()).isEqualByComparingTo("6000");
            assertThat(line.paidAmount()).isEqualByComparingTo("6000");
            assertThat(line.qualityStatus()).isEqualTo("COMPLETE");
        });
        assertThat(payrollSource.cityCollections(tenant, "HZ", octoberStart, novemberStart))
                .singleElement().satisfies(row -> {
                    assertThat(row.sourceId()).isEqualTo("FULL:" + id);
                    assertThat(row.orderNo()).isEqualTo("S-LOCAL");
                    assertThat(row.date()).isEqualTo(oct.getFirst().fullyPaidDate());
                    assertThat(row.amount()).isEqualByComparingTo("6000");
                    assertThat(row.qualityStatus()).isEqualTo("COMPLETE");
                });
        var nov=payrollSource.payrollLines(tenant,"A",null,decemberStart);
        assertThat(nov).hasSize(2).allSatisfy(line -> assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 12)));
        assertThat(payrollSource.cityCollections(tenant, "HZ", novemberStart, decemberStart)).isEmpty();
        var cash=jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=? AND verified=1",java.math.BigDecimal.class,tenant);
        assertThat(cash).isEqualByComparingTo("6000");
    }

    @Test void verifiedAdvanceRetainsCashDayWhenAllocatedToTwoOrdersNextMonth() {
        jdbc.update("""
            INSERT INTO order_sales_order(tenant_id,order_no,owner_employee_code,region_code,source_system_code,
                order_status_code,order_date,payable_amount,paid_amount,unpaid_amount,payment_status_code)
            VALUES (?,'A-1','A','HZ','LOCAL','SUBMITTED','2026-09-05',1200,1200,0,'PAID'),
                   (?,'A-2','A','HZ','LOCAL','SUBMITTED','2026-09-06',900,300,600,'PARTIAL_PAID')
            """,tenant,tenant);
        jdbc.update("""
            INSERT INTO order_fund_document(tenant_id,document_no,direction_code,counterparty_type_code,document_status_code,business_type_code,
             payment_serial_no,occurred_time,amount,customer_id,bank_account_name,settlement_method_code,confirmed_at)
            VALUES(?,'ADV-1','RECEIPT','CUSTOMER','CONFIRMED','ADVANCE','BANK-TEST','2026-09-24',500,123,'样例收款方','BANK','2026-09-26')
            """,tenant);
        jdbc.update("""
            INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,line_amount)
            SELECT tenant_id,id,1,payable_amount FROM order_sales_order WHERE tenant_id=?
            """,tenant);
        jdbc.update("""
            INSERT INTO order_payment_record(tenant_id,payment_no,order_id,customer_id,payment_time,created_time,paid_amount,payment_status_code,transaction_no)
            SELECT tenant_id,'APPLY-ADV',id,123,'2026-09-24','2026-10-02',500,'CHECKED','BANK-TEST'
            FROM order_sales_order WHERE tenant_id=? AND order_no='A-1'
            """,tenant);
        String connector=UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO order_sync_receipt(tenant_id,connector_id,receipt_no,customer_id,amount,occurred_at,source_status,checksum,state)
            VALUES(?,?,'SPLIT-1',123,1000,'2026-09-28','CONFIRMED','local','ALLOCATED')
            """,tenant,connector);
        jdbc.update("""
            INSERT INTO order_payment_record(tenant_id,payment_no,order_id,customer_id,payment_time,created_time,paid_amount,payment_status_code)
            SELECT tenant_id,CONCAT('P-',id),id,123,'2026-09-28','2026-10-08',IF(order_no='A-1',700,300),'CHECKED'
            FROM order_sales_order WHERE tenant_id=?
            """,tenant);
        jdbc.update("""
            INSERT INTO order_sync_allocation(tenant_id,connector_id,receipt_no,order_id,payment_id,amount,evidence,actor_id,created_at)
            SELECT tenant_id,?,'SPLIT-1',order_id,id,paid_amount,'核销凭据','qa','2026-10-08'
            FROM order_payment_record WHERE tenant_id=? AND payment_no LIKE 'P-%'
            """,connector, tenant);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM order_cash_receipt_v WHERE tenant_id=? AND verified=1 AND cash_at<'2026-10-01'",java.math.BigDecimal.class,tenant)).isEqualByComparingTo("1500");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_cash_application_v WHERE tenant_id=? AND effective_at<'2026-10-01'",Integer.class,tenant)).isZero();
        var octoberStart = LocalDateTime.parse("2026-09-30T16:00:00");
        var novemberStart = LocalDateTime.parse("2026-10-31T16:00:00");
        var october=payrollSource.payrollLines(tenant,"A",null,novemberStart);
        assertThat(october).filteredOn(e -> e.orderNo().equals("A-1")).singleElement().satisfies(e -> {
            assertThat(e.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 8));
            assertThat(e.paidAmount()).isEqualByComparingTo("1200");
        });
        assertThat(october).filteredOn(e -> e.orderNo().equals("A-2")).singleElement().satisfies(e -> {
            assertThat(e.fullyPaidDate()).isNull();
            assertThat(e.paidAmount()).isEqualByComparingTo("300");
        });
        assertThat(payrollSource.cityCollections(tenant, "HZ",
                LocalDateTime.parse("2026-08-31T16:00:00"), octoberStart)).isEmpty();
        assertThat(payrollSource.cityCollections(tenant, "HZ", octoberStart, novemberStart))
                .singleElement().satisfies(row -> {
                    assertThat(row.orderNo()).isEqualTo("A-1");
                    assertThat(row.date()).isEqualTo(LocalDate.of(2026, 10, 8));
                    assertThat(row.amount()).isEqualByComparingTo("1200");
                    assertThat(row.qualityStatus()).isEqualTo("COMPLETE");
                });
    }

    @BeforeEach
    void setup() {
        when(units.validUnits(anyString())).thenReturn(Set.of("BOX", "PIECE", "SET"));
        when(employeeDisplay.resolve(any(), anySet()))
                .thenAnswer(
                        inv ->
                                ((Set<String>) inv.getArgument(1))
                                        .stream()
                                                .map(
                                                        code ->
                                                                new com.rigour.order.application
                                                                        .port.out
                                                                        .HrEmployeeDisplayClient
                                                                        .EmployeeDisplay(
                                                                        code, "当前姓名", "INACTIVE", "销售部"))
                                                .toList());
        tenant = UUID.randomUUID().toString();
        UUID user = UUID.randomUUID();
        actor =
                new CallerIdentity(
                        "TENANT",
                        user,
                        UUID.fromString(tenant),
                        user,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of("TENANT_SUPER_ADMIN"),
                        Set.of("*"));
        TestAuthorizationContext.set(actor);
        tx = new TransactionTemplate(manager);
    }

    @AfterEach
    void cleanup() {
        TestAuthorizationContext.clear();
    }

    @Autowired
    com.rigour.order.application.port.out.OrderAuthorityProjectionStore authorityProjection;

    @Autowired
    private com.rigour.order.application.port.out.AnalyticsSourceSnapshotStore sourceSnapshot;

    @Test
    void sourceSnapshotContractUsesOnlyKnownTenantDatasets() {
        String emptyTenant = java.util.UUID.randomUUID().toString();
        for (String dataset :
                java.util.List.of(
                        "ORDER_PAYMENT_RECORD",
                        "ORDER_REFUND_RECORD",
                        "ORDER_SALES_ORDER",
                        "ORDER_SALES_ORDER_LINE")) {
            var page = sourceSnapshot.page(emptyTenant, dataset, "");
            assertThat(page.items()).isEmpty();
            assertThat(page.version()).isEqualTo(sourceSnapshot.version(emptyTenant, dataset));
        }
        assertThatThrownBy(() -> sourceSnapshot.page(emptyTenant, "iam_user", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void analyticsAuthorityUsesFrozenSnapshotAndMarksUnmappedOrderForReview() {
        long first = order("snapshot", 1L), unmapped = order("unmapped", 2L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution(
                                "v1",
                                "EMP-A",
                                10,
                                List.of(1L, 10L),
                                "HZ",
                                List.of("ZJ", "HZ"),
                                true));
        tx.executeWithoutResult(s -> writer.prepare(tenant, first, true, false));
        var page = authorityProjection.page(tenant, 0, 1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().get("employeeCode")).isEqualTo("EMP-A");
        assertThat(page.items().getFirst().get("attributionState")).isEqualTo("FROZEN");
        var next = authorityProjection.page(tenant, first, 1);
        assertThat(next.items().getFirst().get("id")).isEqualTo(unmapped);
        assertThat(next.items().getFirst().get("attributionState")).isEqualTo("REVIEW");
        assertThat(next.items().getFirst().get("employeeCode")).isNull();
    }

    @Autowired com.rigour.order.application.port.out.OrderSalesOrderStore orders;

    @Test
    void ownDraftDoesNotGrantAnotherSalespersonsCustomerAndSubmitRechecksTransferredOwner() {
        long draft = order("draft-scope", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(attribution("a", "EMP-A", 10, List.of(10L), "HZ", List.of("HZ"), true));
        tx.executeWithoutResult(s -> writer.prepare(tenant, draft, false, false));
        when(iam.authorization(any(), any()))
                .thenAnswer(
                        call ->
                                policy(
                                        call.getArgument(1),
                                        List.of(
                                                new Clause(
                                                        UUID.randomUUID(),
                                                        "ORDER",
                                                        "SELF",
                                                        none(),
                                                        all(),
                                                        none(),
                                                        false)),
                                        all(),
                                        all()));
        int revision =
                jdbc.queryForObject(
                        "SELECT revision FROM order_sales_order WHERE tenant_id=? AND id=?",
                        Integer.class,
                        tenant,
                        draft);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(attribution("b", "EMP-B", 20, List.of(20L), "HZ", List.of("HZ"), true));
        assertThatThrownBy(() -> orders.submit(tenant, draft, revision, actor.userId().toString()))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT state FROM order_attribution_snapshot WHERE tenant_id=? AND"
                                        + " order_id=?",
                                String.class,
                                tenant,
                                draft))
                .isEqualTo("DRAFT");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT owner_employee_code FROM order_sales_order WHERE"
                                        + " tenant_id=? AND id=?",
                                String.class,
                                tenant,
                                draft))
                .isEqualTo("EMP-A");
        tx.executeWithoutResult(s -> writer.prepare(tenant, draft, false, false));
        assertThatCode(() -> scopes.requireOrder(tenant, draft, "order:read"))
                .doesNotThrowAnyException();
        assertThatCode(() -> scopes.requireOrder(tenant, draft, "order:update"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> scopes.requireAttributedOrder(tenant, draft, "order:update"))
                .isInstanceOf(AuthorizationDeniedException.class);
        for (String action : List.of("order:create", "order:submit", "order:warehouse:select"))
            assertThatThrownBy(() -> scopes.requireOrder(tenant, draft, action))
                    .isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test
    void relatedDocumentsUseOriginalOrderBeforePaginationAndRejectCrossScopeMutations() {
        long mine = order("mine", 1L), other = order("other", 2L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(attribution("m", "EMP-A", 10, List.of(10L), "HZ", List.of("HZ"), true));
        when(customer.resolve(any(), eq(2L)))
                .thenReturn(attribution("o", "EMP-B", 20, List.of(20L), "NB", List.of("NB"), true));
        tx.executeWithoutResult(
                s -> {
                    writer.prepare(tenant, mine, true, false);
                    writer.prepare(tenant, other, true, false);
                });
        for (long order : List.of(mine, other)) {
            jdbc.update(
                    "INSERT INTO"
                        + " order_payment_record(tenant_id,payment_no,order_id,payment_time,paid_amount)"
                        + " VALUES(?,?,?,UTC_TIMESTAMP(6),10)",
                    tenant,
                    "PAY-" + order,
                    order);
            jdbc.update(
                    "INSERT INTO"
                        + " order_refund_record(tenant_id,refund_no,order_id,refund_time,refund_amount)"
                        + " VALUES(?,?,?,UTC_TIMESTAMP(6),2)",
                    tenant,
                    "REF-" + order,
                    order);
            jdbc.update(
                    "INSERT INTO order_sales_shipment(tenant_id,shipment_no,sales_order_id)"
                            + " VALUES(?,?,?)",
                    tenant,
                    "SHIP-" + order,
                    order);
            jdbc.update(
                    "INSERT INTO"
                        + " order_fund_document(tenant_id,document_no,related_order_id,direction_code,occurred_time,amount)"
                        + " VALUES(?,?,?,'RECEIPT',UTC_TIMESTAMP(6),10)",
                    tenant,
                    "FUND-" + order,
                    order);
        }
        jdbc.update(
                "INSERT INTO"
                    + " order_fund_document(tenant_id,document_no,direction_code,occurred_time,amount)"
                    + " VALUES(?,'NONORDER','RECEIPT',UTC_TIMESTAMP(6),10)",
                tenant);
        for (var entry :
                Map.of(
                                "payment",
                                "order_payment_record",
                                "refund",
                                "order_refund_record",
                                "shipment",
                                "order_sales_shipment",
                                "fund",
                                "order_fund_document")
                        .entrySet()) {
            String action = "order:" + entry.getKey() + ":read";
            when(iam.authorization(any(), eq(action)))
                    .thenReturn(
                            policy(
                                    action,
                                    List.of(
                                            new Clause(
                                                    UUID.randomUUID(),
                                                    "ORDER",
                                                    "SELF",
                                                    none(),
                                                    all(),
                                                    none(),
                                                    false)),
                                    all(),
                                    all()));
            var p = scopes.relatedPredicate(action, entry.getValue());
            var args = new ArrayList<Object>(List.of(tenant));
            args.addAll(p.args());
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM "
                                            + entry.getValue()
                                            + " WHERE tenant_id=? AND "
                                            + p.sql(),
                                    Integer.class,
                                    args.toArray()))
                    .isEqualTo(1);
        }
        var page =
                payments.payments(
                        tenant,
                        0,
                        1,
                        new com.rigour.order.application.port.out.OrderSalesPaymentRecordStore
                                .SalesPaymentSearchCriteria(
                                null, null, null, null, null, null, null, null));
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
        long hidden =
                jdbc.queryForObject(
                        "SELECT id FROM order_payment_record WHERE tenant_id=? AND order_id=?",
                        Long.class,
                        tenant,
                        other);
        assertThat(payments.payment(tenant, hidden)).isEmpty();
        when(iam.authorization(any(), eq("order:fund:read")))
                .thenReturn(
                        policy(
                                "order:fund:read",
                                List.of(
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "ALL",
                                                none(),
                                                all(),
                                                none(),
                                                false)),
                                all(),
                                all()));
        var allFunds = scopes.relatedPredicate("order:fund:read", "order_fund_document");
        var args = new ArrayList<Object>(List.of(tenant));
        args.addAll(allFunds.args());
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM order_fund_document WHERE tenant_id=? AND "
                                        + allFunds.sql(),
                                Integer.class,
                                args.toArray()))
                .isEqualTo(3);
    }

    @Test
    void syncedOrderAndPaymentPersistSourceAuditAndSyncActor() {
        TestAuthorizationContext.set(serviceCallerIdentity());
        Instant sourceCreatedAt = Instant.parse("2026-09-18T02:00:00Z");
        Instant sourceUpdatedAt = Instant.parse("2026-09-19T05:00:00Z");
        Instant syncedAt = Instant.parse("2026-09-21T03:30:00Z");
        var line =
                new com.rigour.order.api.v1.model.SalesOrderLineCommand(
                        10L,
                        11L,
                        "P-SYNC-1",
                        "SKU-SYNC-1",
                        "同步商品",
                        "箱",
                        "BOX",
                        java.math.BigDecimal.ONE,
                        java.math.BigDecimal.TEN,
                        null,
                        java.math.BigDecimal.ZERO,
                        null);
        var command =
                new com.rigour.order.api.v1.model.SalesOrderCommand(
                        1L,
                        "DINGHUOBAO",
                        "DH.SYNC.0001",
                        "PENDING_OUTBOUND",
                        "U-9",
                        "RY0009",
                        "刘鹏昆",
                        "CUS-1",
                        "杭州客户",
                        "张三",
                        "13800000000",
                        "HZ",
                        null,
                        null,
                        null,
                        null,
                        sourceCreatedAt,
                        "NORMAL",
                        "CASH",
                        List.of(),
                        null,
                        null,
                        null,
                        "同步订单",
                        List.of(line),
                        false,
                        0,
                        "DH.SYNC.0001",
                        sourceCreatedAt,
                        sourceUpdatedAt,
                        "U-10",
                        "张艺瀚",
                        "系统自动同步",
                        syncedAt);
        var created = sales.create(command);

        var orderRow =
                jdbc.queryForMap(
                        "SELECT synced_by,synced_at,source_created_at,source_updated_at,"
                                + "source_modifier_id,source_modifier_name FROM order_sales_order"
                                + " WHERE tenant_id=? AND order_no=?",
                        tenant,
                        created.orderNo());
        assertThat(orderRow)
                .containsEntry("synced_by", "系统自动同步")
                .containsEntry("source_modifier_id", "U-10")
                .containsEntry("source_modifier_name", "张艺瀚");
        assertThat(((java.time.LocalDateTime) orderRow.get("synced_at")).toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(syncedAt);
        assertThat(
                        ((java.time.LocalDateTime) orderRow.get("source_created_at"))
                                .toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(sourceCreatedAt);

        var orderPage =
                register.orders(
                        tenant,
                        0,
                        10,
                        new com.rigour.order.application.port.out.OrderRegisterStore.OrderCriteria(
                                created.orderNo(), null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null, null, null));
        var orderView = orderPage.items().getFirst();
        assertThat(orderView.createdBy()).isEqualTo("刘鹏昆");
        assertThat(orderView.updatedBy()).isEqualTo("张艺瀚");
        assertThat(orderView.syncedBy()).isEqualTo("系统自动同步");
        assertThat(orderView.syncedAt()).isEqualTo(syncedAt);

        // 已有订单走来源投影路径时也要刷新来源审计与同步审计。
        Instant projectedAt = syncedAt.plusSeconds(600);
        sales.updateSourceProjection(
                created.id(),
                new com.rigour.order.api.v1.model.SalesOrderSourceProjectionCommand(
                        "COMPLETED",
                        "U-9",
                        "RY0009",
                        "刘鹏昆",
                        null,
                        null,
                        null,
                        null,
                        "HZ",
                        created.revision(),
                        sourceCreatedAt,
                        projectedAt,
                        "U-11",
                        "王五",
                        "系统自动同步",
                        projectedAt));
        var projectedRow =
                jdbc.queryForMap(
                        "SELECT synced_at,source_updated_at,source_modifier_name"
                                + " FROM order_sales_order WHERE tenant_id=? AND id=?",
                        tenant,
                        created.id());
        assertThat(projectedRow).containsEntry("source_modifier_name", "王五");
        assertThat(
                        ((java.time.LocalDateTime) projectedRow.get("synced_at"))
                                .toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(projectedAt);
        assertThat(
                        ((java.time.LocalDateTime) projectedRow.get("source_updated_at"))
                                .toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(projectedAt);

        Instant sourceReceiptAt = Instant.parse("2026-09-02T06:45:37Z");
        var payment =
                payments.create(
                        tenant,
                        "PAY-SYNC-0001",
                        new com.rigour.order.application.port.out.OrderSalesPaymentRecordStore
                                .SalesPaymentWrite(
                                UUID.randomUUID(),
                                "DINGHUOBAO",
                                "SKU-SYNC-R1",
                                created.id(),
                                created.orderNo(),
                                1L,
                                "CUS-1",
                                "杭州客户",
                                "RY0009",
                                "刘鹏昆",
                                sourceReceiptAt,
                                "CASH",
                                java.math.BigDecimal.TEN,
                                List.of(),
                                "同步回款",
                                0,
                                sourceCreatedAt,
                                sourceUpdatedAt,
                                "U-10",
                                "张艺瀚",
                                "系统自动同步",
                                syncedAt),
                        "SYSTEM");
        assertThat(payment.paymentTime()).isEqualTo(sourceReceiptAt);
        var paymentRow =
                jdbc.queryForMap(
                        "SELECT synced_by,synced_at FROM order_payment_record"
                                + " WHERE tenant_id=? AND id=?",
                        tenant,
                        payment.id());
        assertThat(paymentRow).containsEntry("synced_by", "系统自动同步");
        assertThat(
                        ((java.time.LocalDateTime) paymentRow.get("synced_at"))
                                .toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(syncedAt);
        var paymentPage =
                register.payments(
                        tenant,
                        0,
                        10,
                        new com.rigour.order.application.port.out.OrderRegisterStore.PaymentCriteria(
                                null, null, null, null, null, null, null, null, null, null,
                                "PAY-SYNC-0001", null, null, null, null, null, null, null, null, null, null, null));
        var paymentView = paymentPage.items().getFirst();
        assertThat(paymentView.syncedBy()).isEqualTo("系统自动同步");
        assertThat(paymentView.syncedAt()).isEqualTo(syncedAt);

        // 回款更新同样刷新同步审计。
        Instant paymentSyncedAt = syncedAt.plusSeconds(900);
        Instant correctedReceiptAt = Instant.parse("2026-09-03T06:45:37Z");
        var updatedPayment = payments.update(
                tenant,
                payment.id(),
                new com.rigour.order.application.port.out.OrderSalesPaymentRecordStore
                        .SalesPaymentWrite(
                        UUID.randomUUID(),
                        "DINGHUOBAO",
                        "SKU-SYNC-R1",
                        created.id(),
                        created.orderNo(),
                        1L,
                        "CUS-1",
                        "杭州客户",
                        "RY0009",
                        "刘鹏昆",
                        correctedReceiptAt,
                        "CASH",
                        java.math.BigDecimal.TEN,
                        List.of(),
                        "同步回款更新",
                        payment.revision(),
                        sourceCreatedAt,
                        sourceUpdatedAt,
                        "U-10",
                        "张艺瀚",
                        "系统自动同步",
                        paymentSyncedAt),
                "SYSTEM");
        assertThat(updatedPayment.paymentTime()).isEqualTo(correctedReceiptAt);
        assertThat(
                        ((java.time.LocalDateTime)
                                        jdbc.queryForMap(
                                                        "SELECT synced_at FROM order_payment_record"
                                                                + " WHERE tenant_id=? AND id=?",
                                                        tenant,
                                                        payment.id())
                                                .get("synced_at"))
                                .toInstant(java.time.ZoneOffset.UTC))
                .isEqualTo(paymentSyncedAt);
    }

    @Test
    void changedLineLimitIsReadByOrderSaveAndDoesNotChangeAnotherTenant() {
        TestAuthorizationContext.set(
                new CallerIdentity(
                        "TENANT",
                        actor.userId(),
                        actor.tenantId(),
                        actor.userId(),
                        null,
                        actor.sessionId(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("order:write")));
        var original = parameterStore.maximumManualLines(tenant);
        assertThat(original.value()).isEqualTo("200");
        var saved =
                parameterStore.saveMaximumManualLines(
                        tenant,
                        actor.userId().toString(),
                        new com.rigour.order.api.v1.OrderParameterApi.Change("1", 0, "单行订单管理"));
        var line =
                new com.rigour.order.api.v1.model.SalesOrderLineCommand(
                        10L,
                        11L,
                        "P-1",
                        "SKU-1",
                        "商品",
                        "箱",
                        "BOX",
                        java.math.BigDecimal.ONE,
                        java.math.BigDecimal.TEN,
                        null,
                        java.math.BigDecimal.ZERO,
                        null);
        var c =
                new com.rigour.order.api.v1.model.SalesOrderCommand(
                        1L,
                        "CUS-1",
                        "杭州客户",
                        "张三",
                        "13800000000",
                        "HZ",
                        null,
                        null,
                        Instant.parse("2026-09-15T01:00:00Z"),
                        "NORMAL",
                        "CASH",
                        null,
                        java.math.BigDecimal.ONE,
                        "备注",
                        List.of(line, line),
                        false,
                        0);
        assertThatThrownBy(() -> sales.create(c)).hasMessageContaining("明细不能超过1条");
        assertThat(parameterStore.maximumManualLines(UUID.randomUUID().toString()).value())
                .isEqualTo("200");
        assertThatThrownBy(
                        () ->
                                parameterStore.saveMaximumManualLines(
                                        tenant,
                                        actor.userId().toString(),
                                        new com.rigour.order.api.v1.OrderParameterApi.Change(
                                                "2", 0, "旧请求")))
                .hasMessageContaining("已被修改");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM order_parameter_audit WHERE tenant_id=?",
                                Integer.class,
                                tenant))
                .isEqualTo(1);
        parameterStore.saveMaximumManualLines(
                tenant,
                actor.userId().toString(),
                new com.rigour.order.api.v1.OrderParameterApi.Change(
                        "200", saved.revision(), "恢复默认"));
        assertThat(parameterStore.maximumManualLines(tenant).value()).isEqualTo("200");
    }

    @Test
    void freezeUsesCustomerOwnerAndKeepsHistoricalDepartment() {
        long id = order("one", 1L);
        var original =
                attribution("v1", "EMP-A", 10, List.of(10L, 1L), "HZ", List.of("HZ", "ZJ"), true);
        when(customer.resolve(any(), eq(1L))).thenReturn(original);
        tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT owner_employee_code FROM order_sales_order WHERE id=?",
                                String.class,
                                id))
                .isEqualTo("EMP-A");
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution(
                                "v2",
                                "EMP-B",
                                20,
                                List.of(20L, 2L),
                                "NB",
                                List.of("NB", "ZJ"),
                                true));
        assertThatThrownBy(
                        () -> tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false)))
                .hasMessageContaining("已冻结");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT department_id FROM order_attribution_snapshot WHERE"
                                        + " order_id=?",
                                Long.class,
                                id))
                .isEqualTo(10L);
        assertThatThrownBy(() -> writer.rejectFrozenSourceRewrite(tenant, id, "EMP-B", "NB"))
                .hasMessageContaining("历史归属");
    }

    @Test
    void missingOwnerStaysDraftAndChangingVersionRollsBack() {
        long id = order("missing", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(attribution("v0", null, 10, List.of(10L), "HZ", List.of("HZ"), false));
        tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, true));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT order_status_code FROM order_sales_order WHERE id=?",
                                String.class,
                                id))
                .isEqualTo("DRAFT");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT owner_employee_code FROM order_sales_order WHERE id=?",
                                String.class,
                                id))
                .isNull();
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution("v1", "EMP-A", 10, List.of(10L), "HZ", List.of("HZ"), true),
                        attribution("v2", "EMP-B", 20, List.of(20L), "NB", List.of("NB"), true));
        assertThatThrownBy(
                        () -> tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false)))
                .hasMessageContaining("刚刚变更");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT state FROM order_attribution_snapshot WHERE order_id=?",
                                String.class,
                                id))
                .isEqualTo("REVIEW");
    }

    @Test
    void departmentFilterKeepsFrozenSnapshotDepartmentAfterTransfer() {
        long id = order("dept-snapshot", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(attribution("v1", "EMP-A", 10, List.of(10L), "HZ", List.of("HZ"), true));
        tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false));

        // 业务员调岗：当前归属字段改到新部门/新业务员，历史快照仍冻结在部门 10
        jdbc.update("UPDATE order_sales_order SET owner_employee_code='EMP-B' WHERE id=?", id);

        // 数据范围授权：本用例独立声明 order:register-orders:read 全量可见
        when(iam.authorization(any(), eq("order:register-orders:read")))
                .thenReturn(
                        policy(
                                "order:register-orders:read",
                                List.of(
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "ALL",
                                                none(),
                                                all(),
                                                none(),
                                                false)),
                                all(),
                                all()));
        try (var ctx =
                com.rigour.tenant.iam.client.SupplyAuthorizationContext.open(
                        iam, actor, policy("order:register-orders:read", List.of(), all(), all()))) {
            assertThat(ordersInDepartments(Set.of(10L))).contains("dept-snapshot");
            assertThat(ordersInDepartments(Set.of(20L))).doesNotContain("dept-snapshot");
        }
    }

    private List<String> ordersInDepartments(Set<Long> departmentIds) {
        return register
                .orders(
                        tenant,
                        0,
                        50,
                        new com.rigour.order.application.port.out.OrderRegisterStore.OrderCriteria(
                                null, null, null, null, null, null, departmentIds, null, null,
                                null, null, null, null, null, null, null, null, null, null, null, null, null))
                .items()
                .stream()
                .map(item -> item.orderNo())
                .toList();
    }

    @Test
    void warehouseQueueFiltersBeforeCountAndDoesNotExposeOutOfScopeDetails() {
        long mine = order("queue-mine", 1L), other = order("queue-other", 2L);
        jdbc.update(
                "UPDATE order_sales_order SET"
                        + " order_status_code='SUBMITTED',selected_warehouse_id=100 WHERE id=?",
                mine);
        jdbc.update(
                "UPDATE order_sales_order SET"
                        + " order_status_code='SUBMITTED',selected_warehouse_id=200 WHERE id=?",
                other);
        var rule =
                new Clause(
                        UUID.randomUUID(),
                        "FULFILLMENT",
                        "WAREHOUSE",
                        none(),
                        none(),
                        specified("100"),
                        true);
        when(iam.authorization(any(), eq("order:outbound:read")))
                .thenReturn(policy("order:outbound:read", List.of(rule), none(), specified("100")));
        var page = fulfillment.queue(tenant, 0, 1, null, "PENDING");
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items())
                .extracting(com.rigour.order.api.v1.model.OrderFulfillmentQueueView.Item::orderId)
                .containsExactly(String.valueOf(mine));
        assertThat(fulfillment.detail(tenant, mine).order().orderId())
                .isEqualTo(String.valueOf(mine));
        assertThatThrownBy(() -> fulfillment.detail(tenant, other))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(fulfillment.queue(tenant, 1, 1, null, "PENDING").items()).isEmpty();
    }

    @Test
    void clausesDoNotCrossCombineRegionsAndWarehouses() {
        long id = order("warehouse", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution(
                                "v1",
                                "EMP-A",
                                10,
                                List.of(10L, 1L),
                                "HZ",
                                List.of("HZ", "ZJ"),
                                true));
        tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false));
        jdbc.update("UPDATE order_sales_order SET selected_warehouse_id=100 WHERE id=?", id);
        var hz =
                new Clause(
                        UUID.randomUUID(),
                        "FULFILLMENT",
                        "WAREHOUSE",
                        none(),
                        specified("HZ"),
                        specified("100"),
                        true);
        var nb =
                new Clause(
                        UUID.randomUUID(),
                        "FULFILLMENT",
                        "WAREHOUSE",
                        none(),
                        specified("NB"),
                        specified("200"),
                        true);
        when(iam.authorization(any(), eq("order:outbound:confirm")))
                .thenReturn(
                        policy(
                                "order:outbound:confirm",
                                List.of(hz, nb),
                                all(),
                                specified("100", "200")));
        when(iam.authorization(any(), eq("order:warehouse:select")))
                .thenReturn(
                        policy(
                                "order:warehouse:select",
                                List.of(
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "REGION",
                                                none(),
                                                specified("HZ"),
                                                specified("100"),
                                                true),
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "REGION",
                                                none(),
                                                specified("NB"),
                                                specified("200"),
                                                true)),
                                all(),
                                specified("100", "200")));
        assertThat(scopes.permittedWarehouses(tenant, id, List.of(100L, 200L, 300L)))
                .containsExactly(100L);
        scopes.requireOrder(tenant, id, "order:outbound:confirm", 100L);
        assertThatThrownBy(() -> scopes.requireOrder(tenant, id, "order:outbound:confirm", 200L))
                .isInstanceOf(AuthorizationDeniedException.class);
        var dept =
                new Clause(
                        UUID.randomUUID(),
                        "ORDER",
                        "DEPARTMENT",
                        specified("1"),
                        none(),
                        none(),
                        true);
        when(iam.authorization(any(), eq("order:read")))
                .thenReturn(policy("order:read", List.of(dept), all(), none()));
        scopes.requireOrder(tenant, id, "order:read");
        when(iam.authorization(any(), eq("order:read")))
                .thenReturn(
                        policy(
                                "order:read",
                                List.of(
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "DEPARTMENT",
                                                specified("2"),
                                                none(),
                                                none(),
                                                true)),
                                all(),
                                none()));
        assertThatThrownBy(() -> scopes.requireOrder(tenant, id, "order:read"))
                .isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test
    void warehouseSelectionIsLockedAndResultReconciliationIsIdempotent() {
        when(iam.authorization(any(), anyString()))
                .thenAnswer(
                        i ->
                                policy(
                                        i.getArgument(1),
                                        List.of(
                                                new Clause(
                                                        UUID.randomUUID(),
                                                        "FULFILLMENT",
                                                        "ALL",
                                                        none(),
                                                        all(),
                                                        all(),
                                                        true)),
                                        all(),
                                        all()));
        long id = order("fulfill", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution("v1", "EMP-A", 10, List.of(10L), "HZ", List.of("HZ"), true));
        tx.executeWithoutResult(s -> writer.prepare(tenant, id, true, false));
        jdbc.update("UPDATE order_sales_order SET order_status_code='SUBMITTED' WHERE id=?", id);
        jdbc.update(
                "INSERT INTO"
                    + " order_sales_order_line(tenant_id,order_id,line_no,product_id,product_variant_id,product_name_snapshot,unit_code,quantity,unit_price,line_amount)"
                    + " VALUES(?,?,1,10,11,'商品','PCS',2,5,10)",
                tenant,
                id);
        var selected = fulfillment.select(actor, id, 100, 1);
        assertThat(selected.orderRevision()).isEqualTo(2);
        assertThatThrownBy(() -> fulfillment.prepare(actor, id, 200, 2, null, null))
                .hasMessageContaining("已确认的仓库");
        var prepared =
                fulfillment.prepare(actor, id, 100, 2, Instant.parse("2026-09-15T01:00:00Z"), "测试");
        assertThat(fulfillment.prepare(actor, id, 100, 2, null, null).executionId())
                .isEqualTo(prepared.executionId());
        assertThatThrownBy(() -> fulfillment.select(actor, id, 200, 2))
                .hasMessageContaining("已开始履约");
        assertThatThrownBy(
                        () -> tx.executeWithoutResult(s -> writer.requireNoExecution(tenant, id)))
                .hasMessageContaining("执行记录");
        assertThat(fulfillment.claim(actor, prepared.executionId()).lines()).hasSize(1);
        when(iam.authorization(any(), eq("order:outbound:confirm")))
                .thenReturn(
                        new SupplyAuthorizationView(
                                "ACTIVE",
                                actor.tenantId(),
                                actor.userId(),
                                "EMP-A",
                                2,
                                2,
                                1,
                                1,
                                Set.of(),
                                "order:outbound:confirm",
                                false,
                                List.of(),
                                all(),
                                all()));
        assertThatThrownBy(() -> fulfillment.claim(actor, prepared.executionId()))
                .isInstanceOf(AuthorizationDeniedException.class);
        // 恢复专用用例可记录已经发生的 ERP 结果，不能借此新建执行意图。
        var done =
                fulfillment.complete(
                        tenant,
                        prepared.executionId(),
                        999,
                        "CK-999",
                        prepared.stockOutTime(),
                        100);
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(done.orderRevision()).isEqualTo(3);
        assertThat(
                        fulfillment
                                .complete(
                                        tenant,
                                        prepared.executionId(),
                                        999,
                                        "CK-999",
                                        prepared.stockOutTime(),
                                        100)
                                .orderRevision())
                .isEqualTo(3);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT outbound_status_code FROM order_sales_order WHERE id=?",
                                String.class,
                                id))
                .isEqualTo("OUT_CONFIRMED");
        assertThatThrownBy(
                        () ->
                                fulfillment.complete(
                                        tenant,
                                        prepared.executionId(),
                                        998,
                                        "CK-998",
                                        prepared.stockOutTime(),
                                        100))
                .hasMessageContaining("不一致");
    }

    @Autowired com.rigour.order.application.port.out.OrderSalesShipmentStore shipments;

    @Test
    void manualShipmentCannotInventWarehouseOrStockOutReceipt() {
        long id = order("shipment-binding", 1L);
        jdbc.update(
                "UPDATE order_sales_order SET selected_warehouse_id=100 WHERE tenant_id=? AND id=?",
                tenant,
                id);
        when(iam.authorization(any(), any()))
                .thenAnswer(
                        call ->
                                policy(
                                        call.getArgument(1),
                                        List.of(
                                                new Clause(
                                                        UUID.randomUUID(),
                                                        "ORDER",
                                                        "ALL",
                                                        none(),
                                                        none(),
                                                        none(),
                                                        true)),
                                        all(),
                                        all()));
        try (var ctx =
                com.rigour.tenant.iam.client.SupplyAuthorizationContext.open(
                        iam, actor, policy("order:shipment:create", List.of(), all(), all()))) {
            assertThatThrownBy(
                            () ->
                                    shipments.create(
                                            tenant,
                                            "wrong-wh",
                                            shipmentWrite(id, 200L, null, null, "CREATED"),
                                            "actor"))
                    .hasMessageContaining("选仓一致");
            assertThatThrownBy(
                            () ->
                                    shipments.create(
                                            tenant,
                                            "fake-stock",
                                            shipmentWrite(id, 100L, 999L, "FAKE", "CREATED"),
                                            "actor"))
                    .hasMessageContaining("ERP 回执");
            assertThatThrownBy(
                            () ->
                                    shipments.create(
                                            tenant,
                                            "premature",
                                            shipmentWrite(id, 100L, null, null, "SHIPPED"),
                                            "actor"))
                    .hasMessageContaining("尚无已完成");
            var draft =
                    shipments.create(
                            tenant,
                            "logistics-draft",
                            shipmentWrite(id, null, null, null, "CREATED"),
                            "actor");
            assertThat(draft.warehouseId()).isEqualTo(100L);
            assertThat(draft.stockOutOrderId()).isNull();
            jdbc.update(
                    "INSERT INTO"
                        + " order_fulfillment_execution(tenant_id,order_id,execution_id,warehouse_id,order_revision,request_json,request_hash,actor_id,status,erp_stock_out_id,erp_stock_out_no)"
                        + " VALUES(?,?,?,100,1,JSON_OBJECT(),?,'actor','COMPLETED',900,'CK-900')",
                    tenant,
                    id,
                    UUID.randomUUID().toString(),
                    "0".repeat(64));
            var shipped =
                    shipments.create(
                            tenant,
                            "actual-shipped",
                            shipmentWrite(id, null, null, null, "SHIPPED"),
                            "actor");
            assertThat(shipped.stockOutOrderId()).isEqualTo(900L);
            assertThat(shipped.stockOutNo()).isEqualTo("CK-900");
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM order_sales_shipment WHERE tenant_id=?",
                                    Integer.class,
                                    tenant))
                    .isEqualTo(2);
        }
    }

    @Test
    void completionRequiresEveryOrderLineSignedAndDoesNotChangeReceivables() {
        long id = order("lifecycle", 1L);
        jdbc.update("UPDATE order_sales_order SET order_status_code='SUBMITTED',data_quality_status_code='COMPLETE',payable_amount=100,paid_amount=0,unpaid_amount=100 WHERE id=?", id);
        for (int n=1; n<=2; n++) jdbc.update("""
                INSERT INTO order_sales_order_line(tenant_id,order_id,line_no,product_id,product_variant_id,product_name_snapshot,unit_code,quantity,created_by)
                VALUES(?,?,?,1,1,'商品','PIECE',2,'test')
                """, tenant,id,n);
        var lines = jdbc.queryForList("SELECT id FROM order_sales_order_line WHERE tenant_id=? AND order_id=? ORDER BY line_no", Long.class, tenant,id);
        jdbc.update("UPDATE order_sales_order SET selected_warehouse_id=100 WHERE id=?",id);
        jdbc.update("INSERT INTO order_fulfillment_execution(tenant_id,order_id,execution_id,warehouse_id,order_revision,request_json,request_hash,actor_id,status,erp_stock_out_id,erp_stock_out_no) VALUES(?,?,?,100,1,JSON_OBJECT(),?,'actor','COMPLETED',900,'CK-900')",
                tenant,id,UUID.randomUUID().toString(),"0".repeat(64));
        java.util.function.Function<String, SupplyAuthorizationView> lifecyclePolicy = action -> new SupplyAuthorizationView(
                "ACTIVE",actor.tenantId(),actor.userId(),"EMP-A",1,1,1,1,
                Set.of("order:shipment:create","order:shipment:delete"),action,true,
                List.of(new Clause(UUID.randomUUID(),"ORDER","ALL",none(),none(),none(),true)),all(),all());
        when(iam.authorization(any(), any())).thenAnswer(call -> lifecyclePolicy.apply(call.getArgument(1)));
        try (var ctx = com.rigour.tenant.iam.client.SupplyAuthorizationContext.open(
                iam,actor,lifecyclePolicy.apply("order:shipment:create"))) {
        var partial = shipments.create(tenant,"partial", lifecycleShipment(id,lines.get(0),"SIGNED","1"),"test");
        assertThat(orderMainStatus(id)).isEqualTo("SUBMITTED");
        shipments.create(tenant,"remaining-first-line", lifecycleShipment(id,lines.get(0),"SIGNED","1"),"test");
        assertThat(orderMainStatus(id)).isEqualTo("SUBMITTED");
        var last = shipments.create(tenant,"last-line", lifecycleShipment(id,lines.get(1),"SIGNED","2"),"test");
        assertThat(orderMainStatus(id)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT unpaid_amount FROM order_sales_order WHERE id=?", java.math.BigDecimal.class,id)).isEqualByComparingTo("100");
        shipments.delete(tenant,last.id(),last.revision(),"test");
        assertThat(orderMainStatus(id)).isEqualTo("SUBMITTED");
        // 外部来源的签收记录不能代替我方交付确认。
        jdbc.update("UPDATE order_sales_shipment SET source_system_code='DINGHUOBAO' WHERE id=?",partial.id());
        var lastAgain = shipments.create(tenant,"last-again", lifecycleShipment(id,lines.get(1),"SIGNED","2"),"test");
        assertThat(orderMainStatus(id)).isEqualTo("SUBMITTED");
        jdbc.update("UPDATE order_sales_order SET source_system_code='DINGHUOBAO',order_status_code='COMPLETED' WHERE id=?",id);
        shipments.delete(tenant,lastAgain.id(),lastAgain.revision(),"test");
        assertThat(orderMainStatus(id)).isEqualTo("COMPLETED");
        jdbc.update("UPDATE order_sales_order SET source_system_code=NULL,order_status_code='CANCELLED' WHERE id=?",id);
        shipments.create(tenant,"cancelled-order", lifecycleShipment(id,lines.get(0),"SIGNED","1"),"test");
        assertThat(orderMainStatus(id)).isEqualTo("CANCELLED");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"0,UNPAID", "40,PARTIAL_PAID", "100,PAID"})
    void importedCompletionPersistsAcrossAllSyncPathsWithoutChangingReceipts(String paid, String paymentStatus) {
        TestAuthorizationContext.set(serviceCallerIdentity());
        var created = sales.create(importedLifecycleCommand("PENDING_REVIEW", 0));
        assertThat(created.orderStatusCode()).isEqualTo("DRAFT");
        var ongoing = sales.update(created.id(), importedLifecycleCommand("PENDING_OUTBOUND", created.revision()));
        assertThat(ongoing.orderStatusCode()).isEqualTo("SUBMITTED");
        var received = new java.math.BigDecimal(paid);
        var unpaid = new java.math.BigDecimal("100").subtract(received);
        jdbc.update("UPDATE order_sales_order SET paid_amount=?,unpaid_amount=?,payment_status_code=? WHERE id=?",
                received, unpaid, paymentStatus, created.id());
        var completed = sales.update(ongoing.id(), importedLifecycleCommand("COMPLETED", ongoing.revision()));
        assertThat(completed.orderStatusCode()).isEqualTo("COMPLETED");
        assertThat(completed.paymentStatusCode()).isEqualTo(paymentStatus);
        assertThat(completed.paidAmount()).isEqualByComparingTo(received);
        assertThat(completed.unpaidAmount()).isEqualByComparingTo(unpaid);
        var older = sales.update(completed.id(), importedLifecycleCommand("PENDING_OUTBOUND", completed.revision()));
        assertThat(older.orderStatusCode()).isEqualTo("COMPLETED");
        // 模拟旧实现遗留：来源已完成，但主状态未推进。相同来源状态重试必须修正。
        jdbc.update("UPDATE order_sales_order SET order_status_code='SUBMITTED',source_status_code='COMPLETED' WHERE id=?", created.id());
        var repaired = sales.updateSourceStatus(created.id(),
                new com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand("COMPLETED", older.revision()));
        assertThat(repaired.orderStatusCode()).isEqualTo("COMPLETED");
        var replay = sales.updateSourceStatus(created.id(),
                new com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand("COMPLETED", repaired.revision()));
        assertThat(replay.revision()).isEqualTo(repaired.revision());
        var returned = sales.updateSourceProjection(created.id(),
                new com.rigour.order.api.v1.model.SalesOrderSourceProjectionCommand(
                        "RETURNED", null, null, null, null, null, null, null, null, replay.revision()));
        assertThat(returned.orderStatusCode()).isEqualTo("COMPLETED");
        assertThat(returned.sourceStatusCode()).isEqualTo("RETURNED");
        assertThat(returned.paymentStatusCode()).isEqualTo(paymentStatus);
        assertThat(returned.paidAmount()).isEqualByComparingTo(received);
        assertThat(returned.unpaidAmount()).isEqualByComparingTo(unpaid);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_sales_shipment WHERE tenant_id=?", Integer.class, tenant)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_fulfillment_execution WHERE tenant_id=?", Integer.class, tenant)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_payment_record WHERE tenant_id=?", Integer.class, tenant)).isZero();
    }

    private com.rigour.order.api.v1.model.SalesOrderCommand importedLifecycleCommand(String status, int revision) {
        return new com.rigour.order.api.v1.model.SalesOrderCommand(
                1L, "DINGHUOBAO", "DHB-LIFECYCLE", status, null, null, null,
                "C1", "客户", null, null, "HZ", null, null, "EMP-A", "销售员",
                Instant.parse("2026-10-01T00:00:00Z"), null, null, List.of(), null, null, null,
                List.of(new com.rigour.order.api.v1.model.SalesOrderLineCommand(
                        10L, 11L, "P1", "S1", "商品", "规格", "PIECE",
                        new java.math.BigDecimal("2"), new java.math.BigDecimal("50"), null,
                        java.math.BigDecimal.ZERO, null)), true, revision);
    }

    @Autowired com.rigour.order.infrastructure.persistence.repository.JdbcOrderHistorySyncStore historySync;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CANCELLED", "DELETED"})
    void sourceInactiveOrderStaysQueryableWithOriginalLinesAndPayments(String status) {
        TestAuthorizationContext.set(serviceCallerIdentity());
        var created = sales.create(importedLifecycleCommand("COMPLETED", 0));
        jdbc.update("INSERT INTO order_payment_record(tenant_id,payment_no,order_id,paid_amount,payment_status_code,payment_time) VALUES(?,'KEEP-PAY',?,40,'RECEIVED',UTC_TIMESTAMP(6))", tenant, created.id());
        jdbc.update("UPDATE order_sales_order SET paid_amount=40,unpaid_amount=60,payment_status_code='PARTIAL_PAID' WHERE id=?", created.id());
        var command = new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                UUID.randomUUID(), "DHB-LIFECYCLE", status, null, null, null, Instant.parse("2026-11-04T00:00:00Z"));
        historySync.cancelSourceOrder(tenant, "sync-test", command);
        var inactive = sales.salesOrder(created.id());
        assertThat(inactive.orderStatusCode()).isEqualTo(status);
        assertThat(inactive.paidAmount()).isEqualByComparingTo("40");
        assertThat(inactive.unpaidAmount()).isEqualByComparingTo("60");
        assertThat(inactive.lines()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_payment_record WHERE tenant_id=? AND deleted=0", Integer.class, tenant)).isEqualTo(1);
        historySync.cancelSourceOrder(tenant, "sync-test", command);
        assertThat(sales.salesOrder(created.id()).revision()).isEqualTo(inactive.revision());
        var late = sales.updateSourceStatus(created.id(), new com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand("COMPLETED",inactive.revision()));
        assertThat(late.orderStatusCode()).isEqualTo(status);
        var old = new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                command.connectorId(), command.sourceNo(), "DELETED", null, null, null,
                Instant.parse("2026-11-03T00:00:00Z"));
        assertThat(historySync.cancelSourceOrder(tenant, "sync-test", old).state()).isEqualTo("STALE");
        assertThat(sales.salesOrder(created.id()).orderStatusCode()).isEqualTo(status);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CANCELLED", "DELETED"})
    void firstSeenInactiveSourceRetainsKnownInformationWithoutInventingDate(String status) {
        TestAuthorizationContext.set(serviceCallerIdentity());
        var command = new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                UUID.randomUUID(), "DHB-ONLY-NUMBER", status, null, java.math.BigDecimal.ZERO, null, null);
        historySync.cancelSourceOrder(tenant, "sync-test", command);
        historySync.cancelSourceOrder(tenant, "sync-test", command);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_sales_order WHERE tenant_id=? AND deleted=0",Integer.class,tenant)).isEqualTo(1);
        var row = jdbc.queryForMap("SELECT order_status_code,order_date,payable_amount FROM order_sales_order WHERE tenant_id=?",tenant);
        assertThat(row.get("order_status_code")).isEqualTo(status);
        assertThat(row.get("order_date")).isNull();
        assertThat((java.math.BigDecimal)row.get("payable_amount")).isEqualByComparingTo("0");
    }

    @Test
    void cancelledSourceReplaysFillMissingAttributionWithoutChangingKnownFieldsOrMoney() {
        TestAuthorizationContext.set(serviceCallerIdentity());
        var connector = UUID.randomUUID();
        var stamp = Instant.parse("2026-11-08T07:07:13Z");
        historySync.cancelSourceOrder(tenant, "sync-test", new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                connector, "CANCELLED-METADATA", "CANCELLED", null, new java.math.BigDecimal("156"), null, stamp));
        var attribution = new com.rigour.order.api.v1.model.HistorySyncModels.CancelledOrderAttribution(
                1L, "C1", "HZ", "EMP-A", "原业务员", "SOURCE-A", "EMP-A", "原制单人");
        var enriched = new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                connector, "CANCELLED-METADATA", "CANCELLED", null, new java.math.BigDecimal("999"), "取消门店", stamp, attribution);
        historySync.cancelSourceOrder(tenant, "sync-test", enriched);
        var row = jdbc.queryForMap("SELECT * FROM order_sales_order WHERE tenant_id=?",tenant);
        assertThat(row).containsEntry("customer_name_snapshot","取消门店").containsEntry("owner_employee_code","EMP-A")
                .containsEntry("region_code","HZ").containsEntry("source_creator_name","原制单人");
        assertThat((java.math.BigDecimal)row.get("payable_amount")).isEqualByComparingTo("156");
        historySync.cancelSourceOrder(tenant, "sync-test", enriched);
        assertThat(jdbc.queryForMap("SELECT * FROM order_sales_order WHERE tenant_id=?",tenant)).isEqualTo(row);
        historySync.cancelSourceOrder(tenant, "sync-test", new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                connector, "CANCELLED-METADATA", "CANCELLED", null, null, "别的名称", stamp,
                new com.rigour.order.api.v1.model.HistorySyncModels.CancelledOrderAttribution(2L,"C2","OTHER","EMP-B","其他人",null,null,null)));
        assertThat(jdbc.queryForMap("SELECT * FROM order_sales_order WHERE tenant_id=?",tenant)).isEqualTo(row);
        var events=historySync.lifecycleEvents(tenant, ((Number)row.get("id")).longValue());
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo("CANCELLED");
            assertThat(e.operatorName()).isNull();
            assertThat(e.operatedAt()).isNull();
            assertThat(e.detectedAt()).isNotNull();
        });
        assertThat(historySync.lifecycleEvents(UUID.randomUUID().toString(),((Number)row.get("id")).longValue())).isEmpty();
    }

    private String orderMainStatus(long id) {
        return jdbc.queryForObject("SELECT order_status_code FROM order_sales_order WHERE tenant_id=? AND id=?",String.class,tenant,id);
    }

    private com.rigour.order.application.port.out.OrderSalesShipmentStore.SalesShipmentWrite lifecycleShipment(long orderId,long lineId,String status,String quantity) {
        var amount = new java.math.BigDecimal(quantity);
        return new com.rigour.order.application.port.out.OrderSalesShipmentStore.SalesShipmentWrite(
                orderId,"lifecycle",1L,"C1","客户",null,"HZ","EMP-A",null,null,null,status,null,null,Instant.now(),amount,
                List.of(new com.rigour.order.application.port.out.OrderSalesShipmentStore.SalesShipmentLineWrite(
                        lineId,1,1L,1L,null,null,"商品",null,"PIECE",amount,null)),null,0);
    }

    private com.rigour.order.application.port.out.OrderSalesShipmentStore.SalesShipmentWrite
            shipmentWrite(long id, Long wh, Long stock, String stockNo, String status) {
        return new com.rigour.order.application.port.out.OrderSalesShipmentStore.SalesShipmentWrite(
                id,
                "shipment-binding",
                1L,
                "C1",
                "客户",
                null,
                "HZ",
                "EMP-A",
                wh,
                stock,
                stockNo,
                status,
                null,
                null,
                Instant.now(),
                java.math.BigDecimal.ZERO,
                List.of(),
                null,
                0);
    }



    private void reviewPermissions() {
        for (String action :
                List.of(
                        "order:attribution:read",
                        "order:attribution:propose",
                        "order:attribution:approve"))
            when(iam.authorization(any(), eq(action)))
                    .thenReturn(
                            policy(
                                    action,
                                    List.of(
                                            new Clause(
                                                    UUID.randomUUID(),
                                                    "ORDER",
                                                    "ALL",
                                                    none(),
                                                    all(),
                                                    none(),
                                                    false)),
                                    all(),
                                    all()));
    }

    private void otherReviewer() {
        UUID reviewer = UUID.randomUUID();
        TestAuthorizationContext.set(
                new CallerIdentity(
                        "TENANT",
                        reviewer,
                        UUID.fromString(tenant),
                        reviewer,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("order:attribution:approve")));
    }

    @Test
    void reviewedHistoricalAttributionPreservesEvidenceUnknownDepartmentAndAmounts() {
        reviewPermissions();
        long id = order("historical-review", 1L);
        jdbc.update(
                "UPDATE order_sales_order SET"
                    + " source_system_code='FEISHU',source_order_no='original-123',order_status_code='SUBMITTED'"
                    + " WHERE tenant_id=? AND id=?",
                tenant,
                id);
        var before =
                jdbc.queryForMap(
                        "SELECT payable_amount,paid_amount,order_status_code,outbound_status_code"
                            + " FROM order_sales_order WHERE tenant_id=? AND id=?",
                        tenant,
                        id);
        var context = attributionReview.context(id);
        var proposed =
                new com.rigour.order.api.v1.model.OrderAttributionReview.Snapshot(
                        "EMP-HISTORY", "当时姓名", null, null, List.of(), "HZ", List.of("ZJ", "HZ"));
        var command =
                new com.rigour.order.api.v1.model.OrderAttributionReview.Propose(
                        context.orderRevision(),
                        0L,
                        proposed,
                        "归档订单 original-123",
                        "原单业务员与 HR 编码映射已复核；没有历史部门证据",
                        "补齐历史员工与城市");
        var review = attributionReview.propose(id, command);
        assertThat(review.status()).isEqualTo("PENDING");
        assertThat(review.before()).containsKey("order");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM order_attribution_snapshot WHERE tenant_id=?"
                                    + " AND order_id=?",
                                Integer.class,
                                tenant,
                                id))
                .isZero();
        assertThatThrownBy(
                        () ->
                                attributionReview.decide(
                                        id,
                                        review.id(),
                                        new com.rigour.order.api.v1.model.OrderAttributionReview
                                                .Review(true, "已核对")))
                .hasMessageContaining("另一位");
        otherReviewer();
        var applied =
                attributionReview.decide(
                        id,
                        review.id(),
                        new com.rigour.order.api.v1.model.OrderAttributionReview.Review(
                                true, "已核对归档原单"));
        assertThat(applied.status()).isEqualTo("APPLIED");
        var snapshot =
                jdbc.queryForMap(
                        "SELECT * FROM order_attribution_snapshot WHERE tenant_id=? AND order_id=?",
                        tenant,
                        id);
        assertThat(snapshot.get("employee_name")).isEqualTo("当时姓名");
        assertThat(snapshot.get("department_id")).isNull();
        assertThat(snapshot.get("department_path").toString()).isEqualTo("[]");
        assertThat(
                        jdbc.queryForMap(
                                "SELECT"
                                    + " payable_amount,paid_amount,order_status_code,outbound_status_code"
                                    + " FROM order_sales_order WHERE tenant_id=? AND id=?",
                                tenant,
                                id))
                .isEqualTo(before);
        assertThat(snapshot.get("source_version")).isEqualTo("REVIEW:" + review.id());
        assertThatThrownBy(
                        () ->
                                attributionReview.decide(
                                        id,
                                        review.id(),
                                        new com.rigour.order.api.v1.model.OrderAttributionReview
                                                .Review(true, "重复")))
                .hasMessageContaining("已处理");
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        t ->
                                                writer.rejectFrozenSourceRewrite(
                                                        tenant, id, "CURRENT-OWNER", "HZ")))
                .hasMessageContaining("不能改写");
    }

    @Test
    void attributionApprovalCannotMoveOrderOutsideReviewerScopeAndStaleProposalCannotApply() {
        reviewPermissions();
        long id = order("review-scope", 1L);
        when(customer.resolve(any(), eq(1L)))
                .thenReturn(
                        attribution(
                                "original",
                                "EMP-A",
                                10,
                                List.of(1L, 10L),
                                "HZ",
                                List.of("ZJ", "HZ"),
                                true));
        tx.executeWithoutResult(t -> writer.prepare(tenant, id, true, false));
        jdbc.update(
                "UPDATE order_sales_order SET order_status_code='SUBMITTED' WHERE tenant_id=? AND"
                    + " id=?",
                tenant,
                id);
        var original = attributionReview.context(id);
        var request =
                new com.rigour.order.api.v1.model.OrderAttributionReview.Propose(
                        original.orderRevision(),
                        original.snapshotRevision(),
                        new com.rigour.order.api.v1.model.OrderAttributionReview.Snapshot(
                                "EMP-B", "旧姓名", null, null, List.of(), "NB", List.of("ZJ", "NB")),
                        "归档证据",
                        "原单与员工映射",
                        "更正");
        var review = attributionReview.propose(id, request);
        when(iam.authorization(any(), eq("order:attribution:approve")))
                .thenReturn(
                        policy(
                                "order:attribution:approve",
                                List.of(
                                        new Clause(
                                                UUID.randomUUID(),
                                                "ORDER",
                                                "REGION",
                                                none(),
                                                specified("HZ"),
                                                none(),
                                                true)),
                                all(),
                                all()));
        otherReviewer();
        assertThatThrownBy(
                        () ->
                                attributionReview.decide(
                                        id,
                                        review.id(),
                                        new com.rigour.order.api.v1.model.OrderAttributionReview
                                                .Review(true, "已核对")))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT region_code FROM order_attribution_snapshot WHERE"
                                    + " tenant_id=? AND order_id=?",
                                String.class,
                                tenant,
                                id))
                .isEqualTo("HZ");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM order_attribution_adjustment WHERE tenant_id=?"
                                    + " AND id=?",
                                String.class,
                                tenant,
                                review.id()))
                .isEqualTo("PENDING");
        jdbc.update(
                "UPDATE order_sales_order SET revision=revision+1 WHERE tenant_id=? AND id=?",
                tenant,
                id);
        assertThatThrownBy(
                        () ->
                                attributionReview.decide(
                                        id,
                                        review.id(),
                                        new com.rigour.order.api.v1.model.OrderAttributionReview
                                                .Review(true, "已核对")))
                .hasMessageContaining("已变化");
        assertThatThrownBy(
                        () ->
                                attributionReview.decide(
                                        id + 1000,
                                        review.id(),
                                        new com.rigour.order.api.v1.model.OrderAttributionReview
                                                .Review(false, "错误订单")))
                .isInstanceOf(com.rigour.shared.core.exception.BusinessException.class);
    }

    private CallerIdentity serviceCallerIdentity() {
        return new CallerIdentity(
                "SERVICE",
                UUID.randomUUID(),
                actor.tenantId(),
                null,
                null,
                UUID.randomUUID(),
                0,
                0,
                0,
                Set.of("DHB_ORDER_SYNC_SERVICE"),
                Set.of("order:read", "order:write"));
    }

    @Autowired com.rigour.order.application.port.out.OrderSalesOrderStore orderStore;
    @Autowired com.rigour.order.application.port.out.StoreOrderSubmissionStore storeSubmissions;

    @Test
    void boundOrderRequiresLiveAuthorizationAndCompletesAtomicallyWithEffectiveTime() {
        long id=order("store-bound",1L);
        when(iam.authorization(any(),any())).thenAnswer(call -> policy(call.getArgument(1),
                List.of(new Clause(UUID.randomUUID(),"ORDER","ALL",all(),all(),all(),false)),all(),all()));
        jdbc.update("UPDATE order_sales_order SET payable_amount=1000 WHERE id=?",id);
        when(customer.resolve(any(),eq(1L))).thenReturn(attribution("v1","EMP-A",10,List.of(10L),"HZ",List.of("HZ"),true));
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        String request=UUID.randomUUID().toString();
        var pending=storeSubmissions.reserve(tenant,actor.userId().toString(),id,1,"100","200",request,now);
        assertThatThrownBy(()->orderStore.submit(tenant,id,pending.revision(),actor.userId().toString())).hasMessageContaining("尚未授权");
        storeSubmissions.authorize(tenant,actor.userId().toString(),id,request,
                new com.rigour.merchant.api.v1.model.StoreWorkModels.OrderPermit("100","200","232","27","测试门店",3,now),now);
        orderStore.submit(tenant,id,pending.revision(),actor.userId().toString());
        assertThat(jdbc.queryForObject("SELECT store_submission_status FROM order_sales_order WHERE id=?",String.class,id)).isEqualTo("COMPLETED");
        var delivered=new tools.jackson.databind.ObjectMapper().readValue(jdbc.queryForObject("SELECT payload_json FROM order_crm_result_outbox WHERE tenant_id=? AND order_id=? ORDER BY source_revision DESC LIMIT 1",String.class,tenant,id),com.rigour.merchant.api.v1.model.StoreOrderResult.class);
        assertThat(delivered.effectiveAt()).isEqualTo(now);
        assertThat(delivered.submissionStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.salespersonId()).isEqualTo("232");
    }

    private long order(String no, Long customerId) {
        jdbc.update(
                "INSERT INTO"
                    + " order_sales_order(tenant_id,order_no,customer_id,customer_name_snapshot,order_date,owner_employee_code,created_by)"
                    + " VALUES(?,?,?,?,UTC_TIMESTAMP(6),'UNTRUSTED',?)",
                tenant,
                no,
                customerId,
                "测试客户",
                actor.principalId().toString());
        return jdbc.queryForObject(
                "SELECT id FROM order_sales_order WHERE tenant_id=? AND order_no=?",
                Long.class,
                tenant,
                no);
    }

    private CustomerOrderAttributionView attribution(
            String version,
            String employee,
            long dept,
            List<Long> deps,
            String region,
            List<String> regions,
            boolean usable) {
        return new CustomerOrderAttributionView(
                tenant,
                1,
                "C1",
                "客户",
                employee,
                "主责姓名",
                dept,
                "部门",
                deps,
                region,
                regions,
                version,
                1,
                1,
                1,
                Instant.parse("2026-09-15T01:00:00Z"),
                usable,
                usable ? null : "客户尚未分配主责员工");
    }

    private SupplyAuthorizationView policy(
            String action, List<Clause> clauses, Limit region, Limit warehouse) {
        return new SupplyAuthorizationView(
                "ACTIVE",
                actor.tenantId(),
                actor.userId(),
                "EMP-A",
                1,
                1,
                1,
                1,
                Set.of(action),
                action,
                true,
                clauses,
                region,
                warehouse);
    }

    private static Limit none() {
        return new Limit("NONE", List.of());
    }

    private static Limit all() {
        return new Limit("ALL", List.of());
    }

    private static Limit specified(String... refs) {
        return new Limit("SPECIFIED", List.of(refs));
    }



}
