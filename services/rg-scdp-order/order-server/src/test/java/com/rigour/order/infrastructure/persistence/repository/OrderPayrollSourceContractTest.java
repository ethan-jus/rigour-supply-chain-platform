package com.rigour.order.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.rigour.order.api.OrderCostSourceController;
import com.rigour.order.api.v1.model.OrderCityCollectionSourceView;
import com.rigour.order.api.v1.model.OrderPayrollBatchQuery;
import com.rigour.order.api.v1.model.OrderPayrollLineView;
import com.rigour.order.api.v1.model.OrderPayrollSettlementView;
import com.rigour.order.application.port.out.OrderCostSourceStore;
import com.rigour.order.application.service.OrderCostSourceService;
import com.rigour.order.infrastructure.persistence.mapper.OrderCostSourceMapper;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.TestAuthorizationContext;
import com.rigour.shared.core.exception.BusinessException;

import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.*;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Executes the source contract on isolated H2; MySQL migration validation remains separate. */
public class OrderPayrollSourceContractTest {
    JdbcTemplate jdbc;
    OrderCostSourceMapper mapper;
    MybatisPlusOrderCostSourceRepository repository;

    public static LocalDateTime convertZone(LocalDateTime value, String from, String to) {
        return value == null
                ? null
                : value.atOffset(ZoneOffset.of(from))
                        .withOffsetSameInstant(ZoneOffset.of(to))
                        .toLocalDateTime();
    }

    @BeforeEach
    void setup() throws Exception {
        var ds =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:order_payroll_"
                                + UUID.randomUUID()
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute(
                "CREATE ALIAS CONVERT_TZ FOR"
                    + " 'com.rigour.order.infrastructure.persistence.repository.OrderPayrollSourceContractTest.convertZone'");
        jdbc.execute(
                "CREATE TABLE order_sales_order(id BIGINT,tenant_id VARCHAR(36),order_no"
                        + " VARCHAR(50),owner_employee_code VARCHAR(50),region_code"
                        + " VARCHAR(50),order_status_code VARCHAR(20),order_date"
                        + " TIMESTAMP,settlement_not_before TIMESTAMP,payable_amount DECIMAL(18,2),paid_amount"
                        + " DECIMAL(18,2),data_quality_status_code VARCHAR(30),deleted"
                        + " INT,source_system_code VARCHAR(30),register_employee_code VARCHAR(50),"
                        + "register_order_date TIMESTAMP(6),register_department_id BIGINT,synced_by VARCHAR(50),remark VARCHAR(1000))");
        jdbc.execute(
                "CREATE TABLE order_sales_order_line(id BIGINT,tenant_id VARCHAR(36),order_id"
                    + " BIGINT,product_id BIGINT,product_variant_id BIGINT,product_name_snapshot"
                    + " VARCHAR(100),unit_code VARCHAR(20),quantity DECIMAL(18,4),line_amount"
                    + " DECIMAL(18,2),deleted INT)");
        jdbc.execute(
                "CREATE TABLE order_payment_record(id BIGINT,tenant_id VARCHAR(36),order_id"
                    + " BIGINT,paid_amount DECIMAL(18,2),payment_time TIMESTAMP,payment_status_code"
                    + " VARCHAR(20),deleted INT,payment_no VARCHAR(50),payment_owner_code VARCHAR(50),"
                    + " payment_owner_name VARCHAR(128),payment_owner_evidence VARCHAR(1024),"
                    + " allocation_time TIMESTAMP,actual_cash_time TIMESTAMP)");
        jdbc.execute(
                "CREATE TABLE order_refund_record(id BIGINT,tenant_id VARCHAR(36),order_id"
                    + " BIGINT,refund_amount DECIMAL(18,2),refund_time TIMESTAMP,refund_status_code"
                    + " VARCHAR(20),deleted INT)");
        jdbc.execute(
                "CREATE TABLE order_attribution_snapshot(tenant_id VARCHAR(36),order_id"
                        + " BIGINT,employee_code VARCHAR(50),region_code VARCHAR(50),department_id"
                        + " BIGINT,state VARCHAR(20))");
        jdbc.execute("CREATE TABLE order_attribution_adjustment(tenant_id VARCHAR,order_id BIGINT,status VARCHAR)");
        jdbc.execute("CREATE TABLE order_financial_event(tenant_id VARCHAR,order_id BIGINT,deleted INT,event_type VARCHAR,effective_at TIMESTAMP)");
        jdbc.execute("ALTER TABLE order_payment_record ADD payment_owner_department_id BIGINT");
        jdbc.execute(
                """
                CREATE VIEW order_verified_payment_v AS
                SELECT p.*,COALESCE(allocation_time,payment_time) AS allocation_effective_at,
                       COALESCE(actual_cash_time,payment_time) AS actual_cash_at
                FROM order_payment_record p
                WHERE p.payment_status_code='CHECKED' AND p.deleted=0 AND p.paid_amount>0
                """);
        jdbc.execute("ALTER TABLE order_sales_order ADD settlement_reduction_amount DECIMAL(24,6)");
        jdbc.execute("CREATE TABLE order_dhb_return_evidence_v(tenant_id VARCHAR,order_id BIGINT,return_nos VARCHAR,return_count INT,return_amount DECIMAL,returned_at TIMESTAMP,review_flag INT,refund_nos VARCHAR)");
        jdbc.execute("CREATE TABLE order_dhb_receipt_reversal(tenant_id VARCHAR,order_id BIGINT,reversal_no VARCHAR,occurred_at TIMESTAMP)");
        jdbc.execute("ALTER TABLE order_sales_order ADD payment_status_code VARCHAR DEFAULT 'PAID'");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource(
                "db/migration/V93__confirmed_settlement_shares.sql")).execute(jdbc.getDataSource());
        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(OrderCostSourceMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OrderCostSourceMapper.class);
        repository = new MybatisPlusOrderCostSourceRepository(mapper, null);
        jdbc.update(
                "INSERT INTO order_sales_order(id,tenant_id,order_no,owner_employee_code,region_code,"
                        + "order_status_code,order_date,payable_amount,paid_amount,data_quality_status_code,"
                        + "deleted,source_system_code)"
                        + " VALUES(1,'t','ORDER-1','NEW','NEW-CITY','COMPLETED','2026-09-01"
                        + " 02:00:00',6000,6000,'COMPLETE',0,NULL)");
        jdbc.update(
                "INSERT INTO order_sales_order_line"
                    + " VALUES(1,'t',1,1,1,'方便面','BOX',10,1000,0),(2,'t',1,2,2,'台呢','BOX',10,5000,0)");
        jdbc.update(
                "INSERT INTO order_attribution_snapshot"
                        + " VALUES('t',1,'ORIGINAL','ORIGINAL-CITY',7,'FROZEN')");
        jdbc.update(
                """
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted)
                VALUES (1,'t',1,2000,'2026-09-10 02:00:00','CHECKED',0),(2,'t',1,4000,'2026-10-01 17:00:00','CHECKED',0)
                """);
    }

    @Test
    void reductionMovesOnlySettlementAcrossShanghaiMonthBoundary() {
        paymentOwner(1, "OPENING", "OK");
        jdbc.update("UPDATE order_sales_order SET settlement_not_before='2026-11-30 16:00:00'");
        jdbc.update("UPDATE order_payment_record SET payment_owner_code='CLOSER', payment_owner_evidence='OK' WHERE id=2");
        assertThat(settlements("t", "OPENING", 12)).isEmpty();
        assertThat(settlements("t", "CLOSER", 10)).isEmpty();
        assertThat(settlements("t", "CLOSER", 11)).isEmpty();
        assertThat(settlements("t", "CLOSER", 12)).singleElement().satisfies(row -> {
            assertThat(row.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 12, 1));
            assertThat(row.actualCashDate()).isEqualTo(LocalDate.of(2026, 10, 2));
        });
        assertThat(settlements("t", "CLOSER", 12).getFirst().settlementMethod()).isEqualTo("其他调整结清");
        jdbc.update("UPDATE order_sales_order SET settlement_reduction_amount=500");
        jdbc.update("INSERT INTO order_dhb_return_evidence_v VALUES ('t',1,'TH1',1,500,'2026-11-30 16:00:00',0,'FP1')");
        jdbc.update("INSERT INTO order_dhb_receipt_reversal VALUES ('t',1,'FR1','2026-11-30 16:00:00')");
        assertThat(settlements("t", "CLOSER", 12)).singleElement().satisfies(row -> {
            assertThat(row.settlementMethod()).isEqualTo("退货结清");
            assertThat(row.returnNos()).isEqualTo("TH1");
            assertThat(row.refundNos()).isEqualTo("FP1");
            assertThat(row.reversalNos()).isEqualTo("FR1");
            assertThat(row.orderAmount()).isEqualByComparingTo("6000");
        });
        jdbc.update("UPDATE order_dhb_return_evidence_v SET return_count=2");
        assertThat(settlements("t", "CLOSER", 12).getFirst().settlementMethod()).isEqualTo("调整结清（退货待核）");
        assertThat(settlements("another", "CLOSER", 12)).isEmpty();
        jdbc.update("UPDATE order_sales_order SET settlement_not_before='2026-09-30 16:00:00'");
        assertThat(settlements("t", "CLOSER", 10)).singleElement()
                .satisfies(row -> assertThat(row.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2)));
    }

    @Test
    void wholeMixedOrderWaitsUntilFullPaymentAndUsesFrozenAttribution() {
        var september =
                mapper.payrollLines("t", "ORIGINAL", null, LocalDateTime.of(2026, 9, 30, 16, 0));
        assertThat(september).hasSize(2);
        assertThat(september)
                .allSatisfy(
                        line -> {
                            assertThat(line.fullyPaidDate()).isNull();
                            assertThat(line.paidAmount()).isEqualByComparingTo("2000");
                            assertThat(line.orderLineTotal()).isEqualByComparingTo("6000");
                        });
        var october =
                mapper.payrollLines(
                        "t", null, "ORIGINAL-CITY", LocalDateTime.of(2026, 10, 31, 16, 0));
        assertThat(october).hasSize(2);
        assertThat(october)
                .allSatisfy(
                        line -> {
                            assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                            assertThat(line.employeeCode()).isEqualTo("ORIGINAL");
                            assertThat(line.departmentId()).isEqualTo(7);
                            assertThat(line.cityCode()).isEqualTo("ORIGINAL-CITY");
                        });
        assertThat(mapper.payrollLines("t", "NEW", null, LocalDateTime.of(2026, 10, 31, 16, 0)))
                .isEmpty();
        assertThat(
                        mapper.payrollLines(
                                "other", "ORIGINAL", null, LocalDateTime.of(2026, 10, 31, 16, 0)))
                .isEmpty();
    }

    @Test
    void bothPayrollSourcesReturnTheVerifiedDepartmentAtTheTimeOfTheOrder() {
        paymentOwner(1, "CLOSER", "CONFIRMED");
        paymentOwner(2, "CLOSER", "CONFIRMED");
        jdbc.update("""
                UPDATE order_sales_order
                SET source_system_code='DHB',register_employee_code=owner_employee_code,
                    register_order_date=order_date,register_department_id=9
                """);

        assertPayrollDepartment("ORIGINAL", 7L);
        jdbc.update("UPDATE order_attribution_snapshot SET department_id=NULL");
        assertPayrollDepartment("ORIGINAL", null);

        jdbc.update("DELETE FROM order_attribution_snapshot");
        assertPayrollDepartment("NEW", 9L);

        jdbc.update("UPDATE order_sales_order SET register_order_date='2026-09-01 02:00:00.000001'");
        assertPayrollDepartment("NEW", null);
        jdbc.update("UPDATE order_sales_order SET register_order_date=order_date,register_employee_code='OTHER'");
        assertPayrollDepartment("NEW", null);
    }

    private void assertPayrollDepartment(String originalEmployee, Long originalDepartment) {
        var lines = mapper.payrollLines("t", originalEmployee, null, LocalDateTime.of(2026, 10, 31, 16, 0));
        assertThat(lines).hasSize(2).allSatisfy(line -> {
            assertThat(line.employeeCode()).isEqualTo(originalEmployee);
            assertThat(line.departmentId()).isEqualTo(originalDepartment);
            assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
        });
        assertThat(settlements("t", "CLOSER", 10)).singleElement().satisfies(settlement -> {
            assertThat(settlement.originalEmployeeCode()).isEqualTo(originalEmployee);
            assertThat(settlement.originalDepartmentId()).isEqualTo(originalDepartment);
            assertThat(settlement.paymentOwnerCode()).isEqualTo("CLOSER");
            assertThat(settlement.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
        });
    }

    @Test
    void cityCountsOneSettledOrderAcrossCollectorsMonthsProductsAndOverpayments() {
        paymentOwner(1, "A", "CONFIRMED");
        paymentOwner(2, "B", "CONFIRMED");
        jdbc.update("""
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted)
                VALUES (3,'t',1,100,'2026-11-01 02:00:00','CHECKED',0),
                       (99,'other',1,9999,'2026-09-10 02:00:00','CHECKED',0)
                """);
        assertThat(citySettlements(9)).isEmpty();
        assertThat(citySettlements(10)).singleElement().satisfies(row -> {
            assertThat(row.sourceId()).isEqualTo("FULL:1");
            assertThat(row.orderNo()).isEqualTo("ORDER-1");
            assertThat(row.cityCode()).isEqualTo("ORIGINAL-CITY");
            assertThat(row.qualityStatus()).isEqualTo("COMPLETE");
            assertThat(row.date()).isEqualTo(LocalDate.of(2026, 10, 2));
            assertThat(row.amount()).isEqualByComparingTo("6000");
        });
        assertThat(citySettlements(11)).isEmpty();
        var from = LocalDate.of(2026, 10, 1);
        assertThat(repository.cityCollections("t", "NEW-CITY", from, from.withDayOfMonth(31))).isEmpty();
        assertThat(repository.cityCollections("other", "ORIGINAL-CITY", from, from.withDayOfMonth(31))).isEmpty();
    }

    @Test
    void cityUsesReturnAdjustedPayableAndShanghaiMonthEvenWhenProductLinesAreMissing() {
        paymentOwner(1, "A", "CONFIRMED");
        jdbc.update("DELETE FROM order_payment_record WHERE id=2");
        jdbc.update("DELETE FROM order_sales_order_line");
        jdbc.update("""
                UPDATE order_sales_order SET payable_amount=2000,paid_amount=2000,
                    settlement_reduction_amount=4000,settlement_not_before='2026-11-30 16:00:00'
                """);
        jdbc.update("INSERT INTO order_dhb_return_evidence_v VALUES ('t',1,'TH1',1,4000,'2026-11-30 16:00:00',0,NULL)");
        var personal = settlements("t", "A", 12).getFirst();
        assertThat(personal.settlementMethod()).isEqualTo("退货结清");
        assertThat(citySettlements(9)).isEmpty();
        assertThat(citySettlements(11)).isEmpty();
        assertThat(citySettlements(12)).singleElement().satisfies(row -> {
            assertThat(row.date()).isEqualTo(LocalDate.of(2026, 12, 1)).isEqualTo(personal.fullyPaidDate());
            assertThat(row.amount()).isEqualByComparingTo("2000").isEqualByComparingTo(personal.orderAmount());
        });
        jdbc.update("UPDATE order_sales_order SET payable_amount=0");
        assertThat(citySettlements(12)).isEmpty();
    }

    @Test
    void cityRequiresFullVerifiedSettlementAndAnEligibleOrder() {
        jdbc.update("UPDATE order_payment_record SET payment_status_code='RECEIVED' WHERE id=2");
        assertThat(citySettlements(10)).isEmpty();
        jdbc.update("UPDATE order_payment_record SET payment_status_code='CHECKED' WHERE id=2");
        jdbc.update("UPDATE order_sales_order SET payment_status_code='PARTIAL_PAID'");
        assertThat(citySettlements(10)).isEmpty();
        jdbc.update("UPDATE order_sales_order SET payment_status_code='PAID',order_status_code='CANCELLED'");
        assertThat(citySettlements(10)).isEmpty();
        jdbc.update("UPDATE order_sales_order SET order_status_code='COMPLETED',deleted=1");
        assertThat(citySettlements(10)).isEmpty();
        jdbc.update("UPDATE order_sales_order SET deleted=0");
        jdbc.update("INSERT INTO order_refund_record VALUES(1,'t',1,200,'2026-09-20 02:00:00','CONFIRMED',0)");
        assertThat(citySettlements(10)).isEmpty();
    }

    @Test
    void cityAndProductSourcesShareReviewAndNonCashCutoffChecks() {
        jdbc.update("INSERT INTO order_financial_event VALUES ('t',1,0,'WRITE_OFF','2026-10-31 16:00:00')");
        assertOctoberQuality("COMPLETE");
        jdbc.update("UPDATE order_financial_event SET effective_at='2026-10-31 15:59:59'");
        assertOctoberQuality("NON_CASH_SETTLEMENT");
        jdbc.update("INSERT INTO order_attribution_adjustment VALUES ('t',1,'PENDING')");
        assertOctoberQuality("ATTRIBUTION_PENDING");
    }

    private void assertOctoberQuality(String status) {
        assertThat(citySettlements(10)).extracting(OrderCityCollectionSourceView::qualityStatus).containsExactly(status);
        assertThat(repository.payrollLines("t", null, "ORIGINAL-CITY", LocalDate.of(2026, 10, 31)))
                .extracting(OrderPayrollLineView::qualityStatus).containsExactly(status, status);
    }

    private List<OrderCityCollectionSourceView> citySettlements(int month) {
        var from = LocalDate.of(2026, month, 1);
        return repository.cityCollections("t", "ORIGINAL-CITY", from, from.plusMonths(1).minusDays(1));
    }

    @Test
    void importedOrderUsesItsRecordedOwnerButNeverBypassesExistingReviewOrMissingOwner() {
        jdbc.update("DELETE FROM order_attribution_snapshot");
        jdbc.update("UPDATE order_sales_order SET source_system_code='DHB'");
        var until = LocalDateTime.of(2026, 10, 31, 16, 0);
        var from = LocalDateTime.of(2026, 8, 31, 16, 0);
        assertThat(mapper.cityCollections("t", "NEW-CITY", from, until))
                .hasSize(1)
                .allSatisfy(row -> assertThat(row.qualityStatus()).isEqualTo("COMPLETE"));
        assertThat(mapper.payrollLines("t", "NEW", null, until))
                .allSatisfy(
                        line -> {
                            assertThat(line.employeeCode()).isEqualTo("NEW");
                            assertThat(line.cityCode()).isEqualTo("NEW-CITY");
                            assertThat(line.qualityStatus()).isEqualTo("COMPLETE");
                        });
        jdbc.update(
                "INSERT INTO order_attribution_snapshot VALUES('t',1,'NEW','NEW-CITY',7,'REVIEW')");
        assertThat(mapper.cityCollections("t", "NEW-CITY", from, until))
                .hasSize(1)
                .allSatisfy(
                        row -> assertThat(row.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
        assertThat(mapper.payrollLines("t", "NEW", null, until))
                .allSatisfy(
                        line -> assertThat(line.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
        jdbc.update("DELETE FROM order_attribution_snapshot");
        jdbc.update("UPDATE order_sales_order SET owner_employee_code=NULL");
        assertThat(mapper.cityCollections("t", "NEW-CITY", from, until))
                .hasSize(1)
                .allSatisfy(
                        row -> assertThat(row.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
        assertThat(mapper.payrollLines("t", null, "NEW-CITY", until))
                .allSatisfy(
                        line -> assertThat(line.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
        jdbc.update(
                "UPDATE order_sales_order SET owner_employee_code='NEW',source_system_code=NULL");
        assertThat(mapper.cityCollections("t", "NEW-CITY", from, until))
                .hasSize(1)
                .allSatisfy(
                        row -> assertThat(row.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
        assertThat(mapper.payrollLines("t", "NEW", null, until))
                .allSatisfy(
                        line -> assertThat(line.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING"));
    }

    @Test
    void priorMonthOrderSettlesInSeptemberOnceAndLaterReceiptDoesNotMoveSettlementMonth() {
        jdbc.update("UPDATE order_sales_order SET order_date='2026-08-18 02:00:00'");
        jdbc.update(
                "UPDATE order_payment_record SET payment_time='2026-09-30 15:59:59' WHERE id=2");
        jdbc.update(
                """
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted)
                VALUES (3,'t',1,100,'2026-10-05 02:00:00','RECEIVED',0),
                       (4,'t',1,9000,'2026-08-20 02:00:00','PENDING',0),
                       (5,'t',1,9000,'2026-08-20 02:00:00','RECEIVED',1)
                """);
        var september =
                mapper.payrollLines("t", "ORIGINAL", null, LocalDateTime.of(2026, 9, 30, 16, 0));
        assertThat(september)
                .hasSize(2)
                .allSatisfy(
                        line -> {
                            assertThat(line.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 9, 30));
                            assertThat(line.paidAmount()).isEqualByComparingTo("6000");
                        });
        assertThat(
                        mapper.payrollLines(
                                "t", "ORIGINAL", null, LocalDateTime.of(2026, 10, 31, 16, 0)))
                .allSatisfy(
                        line ->
                                assertThat(line.fullyPaidDate())
                                        .isEqualTo(LocalDate.of(2026, 9, 30)));
    }

    @Test
    void refundBeforeThresholdDoesNotCreateFalseFullyPaidEvent() {
        jdbc.update(
                "INSERT INTO order_refund_record VALUES(1,'t',1,1000,'2026-09-20"
                        + " 02:00:00','CONFIRMED',0)");
        assertThat(
                        mapper.payrollLines(
                                "t", "ORIGINAL", null, LocalDateTime.of(2026, 10, 31, 16, 0)))
                .allSatisfy(
                        line -> {
                            assertThat(line.fullyPaidDate()).isNull();
                            assertThat(line.refundedAmount()).isEqualByComparingTo("1000");
                        });
    }

    @Test
    void closingPayerReceivesWholeOrderAndProductsWithoutUnconfirmedOrSurplusPayments() {
        paymentOwner(1, "A", "MANUALLY_CONFIRMED");
        paymentOwner(2, "B", "MANUALLY_CONFIRMED");
        jdbc.update(
                """
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted,
                                                 payment_no,payment_owner_code,payment_owner_evidence)
                VALUES (3,'t',1,100,'2026-10-07 02:00:00','CHECKED',0,'OTHER-PAYMENT','C','CONFIRMED'),
                       (4,'t',1,9000,'2026-09-09 02:00:00','RECEIVED',0,'UNVERIFIED','A','CONFIRMED'),
                       (5,'other',1,9000,'2026-09-09 02:00:00','CHECKED',0,'FOREIGN','A','CONFIRMED')
                """);
        jdbc.update(
                "INSERT INTO order_sales_order_line VALUES"
                        + "(3,'other',1,1,1,'不属于当前租户','BOX',10,5000,0),"
                        + "(4,'t',1,1,1,'已删除','BOX',10,5000,1)");

        assertThat(settlements("t", "B", 9)).isEmpty();
        assertThat(settlements("t", "A", 9)).isEmpty();
        assertThat(settlements("t", "A", 10)).isEmpty();
        assertThat(settlements("t", "C", 10)).isEmpty();
        assertThat(settlements("t", "ORIGINAL", 10)).isEmpty();
        assertThat(settlements("other", "A", 9)).isEmpty();
        assertThat(settlements("t", "B", 10))
                .singleElement()
                .satisfies(
                        settlement -> {
                            assertThat(settlement.orderId()).isEqualTo("1");
                            assertThat(settlement.orderNo()).isEqualTo("ORDER-1");
                            assertThat(settlement.originalEmployeeCode()).isEqualTo("ORIGINAL");
                            assertThat(settlement.orderCityCode()).isEqualTo("ORIGINAL-CITY");
                            assertThat(settlement.orderDate()).isEqualTo(LocalDate.of(2026, 9, 1));
                            assertThat(settlement.orderAtUtc()).isEqualTo(LocalDateTime.of(2026, 9, 1, 2, 0));
                            assertThat(settlement.originalDepartmentId()).isEqualTo(7L);
                            assertThat(settlement.verifiedPaidAmount()).isEqualByComparingTo("6000");
                            assertThat(settlement.paymentId()).isEqualTo("2");
                            assertThat(settlement.paymentNo()).isEqualTo("PAY-2");
                            assertThat(settlement.paymentOwnerCode()).isEqualTo("B");
                            assertThat(settlement.paymentOwnerName()).isEqualTo("回款人B");
                            assertThat(settlement.paymentOwnerEvidence()).isEqualTo("MANUALLY_CONFIRMED");
                            assertThat(settlement.qualityStatus()).isEqualTo("COMPLETE");
                            assertThat(settlement.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                            assertThat(settlement.actualCashDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                            assertThat(settlement.orderAmount()).isEqualByComparingTo("6000");
                            assertThat(settlement.lines())
                                    .extracting(OrderPayrollSettlementView.ProductLine::lineId)
                                    .containsExactly("1", "2");
                            assertThat(settlement.lines().getLast().productVariantId()).isEqualTo(2L);
                            assertThat(settlement.lines().getLast().unit()).isEqualTo("BOX");
                            assertThat(settlement.lines()).allSatisfy(line ->
                                    assertThat(line.quantity()).isEqualByComparingTo("10"));
                            assertThat(settlement.lines().getLast().lineAmount()).isEqualByComparingTo("5000");
                        });
    }

    @Test
    void onlyClosingOwnerEvidenceIsRequiredAndTheAdjustedPayableCapsTheAward() {
        paymentOwner(1, "A", null);
        paymentOwner(2, "B", "CONFIRMED");
        jdbc.update("""
                UPDATE order_sales_order SET payable_amount=1000,paid_amount=1000,
                       settlement_reduction_amount=5000,settlement_not_before='2026-11-30 16:00:00'
                """);
        jdbc.update("UPDATE order_payment_record SET paid_amount=CASE WHEN id=1 THEN 600 ELSE 400 END");
        var december = LocalDate.of(2026, 12, 1);
        var batch = repository.payrollSettlementsBatch("t", List.of("A", "B", "ORIGINAL"),
                december, december.withDayOfMonth(31));
        assertThat(batch.get("A")).isEmpty();
        assertThat(batch.get("ORIGINAL")).isEmpty();
        assertThat(settlements("t", "B", 10)).isEmpty();
        assertThat(batch.get("B")).isEqualTo(settlements("t", "B", 12)).singleElement().satisfies(row -> {
            assertThat(row.paymentOwnerCode()).isEqualTo("B");
            assertThat(row.paymentId()).isEqualTo("2");
            assertThat(row.qualityStatus()).isEqualTo("COMPLETE");
            assertThat(row.orderAmount()).isEqualByComparingTo("1000");
            assertThat(row.actualCashDate()).isEqualTo(LocalDate.of(2026, 10, 2));
            assertThat(row.fullyPaidDate()).isEqualTo(december);
            assertThat(row.lines()).hasSize(2).allSatisfy(line -> assertThat(line.quantity()).isEqualByComparingTo("10"));
        });
        jdbc.update("UPDATE order_payment_record SET paid_amount=450 WHERE id=2");
        assertThat(settlements("t", "B", 12)).singleElement().satisfies(row -> {
            assertThat(row.verifiedPaidAmount()).isEqualByComparingTo("1050");
            assertThat(row.orderAmount()).isEqualByComparingTo("1000");
        });
    }

    @Test
    void settlementKeepsClosingPayerWhileTheOrderCityFollowsEffectiveAttribution() {
        paymentOwner(1, "A", "CONFIRMED");
        paymentOwner(2, "B", "CONFIRMED");
        jdbc.update("UPDATE order_attribution_snapshot SET region_code='NINGBO' WHERE tenant_id='t' AND order_id=1");
        assertThat(settlements("t", "B", 10))
                .singleElement()
                .satisfies(settlement -> {
                    assertThat(settlement.orderCityCode()).isEqualTo("NINGBO");
                    assertThat(settlement.paymentOwnerCode()).isEqualTo("B");
                    assertThat(settlement.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 10, 2));
                });
        jdbc.update("UPDATE order_attribution_snapshot SET state='REVIEW' WHERE tenant_id='t' AND order_id=1");
        assertThat(settlements("t", "B", 10))
                .singleElement()
                .satisfies(settlement -> {
                    assertThat(settlement.orderCityCode()).isEqualTo("NEW-CITY");
                    assertThat(settlement.qualityStatus()).isEqualTo("ATTRIBUTION_PENDING");
                });
    }

    @Test
    void cityManagerDefaultIsNotSalesEvidenceWithoutAConfirmedSnapshot() {
        paymentOwner(1, "A", "CONFIRMED");
        paymentOwner(2, "B", "CONFIRMED");
        jdbc.update("DELETE FROM order_attribution_snapshot WHERE tenant_id='t' AND order_id=1");
        String defaultNote = "订货宝订单未设置业务员，按宁波市城市负责人默认归属：城市负责人";
        jdbc.update("""
                UPDATE order_sales_order SET source_system_code='DINGHUOBAO',synced_by='系统自动同步',
                  register_employee_code=owner_employee_code,register_order_date=order_date,
                  register_department_id=23,remark=? WHERE tenant_id='t' AND id=1
                """, "客户备注仅引用：" + defaultNote);
        assertThat(settlements("t", "B", 10)).singleElement().satisfies(row -> {
            assertThat(row.originalEmployeeCode()).isEqualTo("NEW");
            assertThat(row.originalDepartmentId()).isEqualTo(23L);
            assertThat(row.bookedEmployeeCode()).isNull();
        });
        jdbc.update("UPDATE order_sales_order SET remark=? WHERE tenant_id='t' AND id=1", "保留业务备注\n" + defaultNote);
        assertThat(settlements("t", "B", 10)).singleElement().satisfies(row -> {
            assertThat(row.originalEmployeeCode()).isNull();
            assertThat(row.originalDepartmentId()).isNull();
            assertThat(row.bookedEmployeeCode()).isEqualTo("NEW");
            assertThat(row.qualityStatus()).isEqualTo("COMPLETE");
            assertThat(row.paymentOwnerCode()).isEqualTo("B");
            assertThat(row.verifiedPaidAmount()).isEqualByComparingTo("6000");
            assertThat(row.orderCityCode()).isEqualTo("NEW-CITY");
        });
        jdbc.update("INSERT INTO order_attribution_snapshot VALUES('t',1,'VERIFIED','NEW-CITY',7,'FROZEN')");
        assertThat(settlements("t", "B", 10)).singleElement().satisfies(row -> {
            assertThat(row.originalEmployeeCode()).isEqualTo("VERIFIED");
            assertThat(row.originalDepartmentId()).isEqualTo(7L);
            assertThat(row.bookedEmployeeCode()).isNull();
            assertThat(row.paymentOwnerCode()).isEqualTo("B");
        });
    }

    @Test
    void firstClosingPaymentWithoutOwnerEvidenceStaysPendingEvenWithSameTimeIdentifiedPayment() {
        paymentOwner(1, "A", "CONFIRMED");
        paymentOwner(2, "B", "   ");
        jdbc.update(
                """
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted,
                                                 payment_owner_code,payment_owner_evidence)
                VALUES (3,'t',1,500,'2026-10-01 17:00:00','CHECKED',0,'C','CONFIRMED')
                """);
        for (String employee : List.of("A", "B", "ORIGINAL")) {
            assertThat(settlements("t", employee, 10))
                    .singleElement()
                    .satisfies(
                            settlement -> {
                                assertThat(settlement.paymentId()).isEqualTo("2");
                                assertThat(settlement.paymentOwnerCode()).isNull();
                                assertThat(settlement.qualityStatus()).isEqualTo("PAYMENT_OWNER_PENDING");
                            });
        }
        assertThat(settlements("t", "C", 10)).isEmpty();
        assertThat(settlements("t", "OTHER", 10)).isEmpty();
    }

    @Test
    void refundBeforeThresholdWaitsForNextReceiptAndUsesAllocationDateForAdvance() {
        paymentOwner(1, "A", "CONFIRMED");
        paymentOwner(2, "B", "CONFIRMED");
        jdbc.update(
                "INSERT INTO order_refund_record VALUES(1,'t',1,1000,'2026-09-20"
                        + " 02:00:00','CONFIRMED',0)");
        assertThat(settlements("t", "B", 10)).isEmpty();

        jdbc.update(
                """
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted,
                                                 payment_owner_code,payment_owner_evidence,allocation_time,actual_cash_time)
                VALUES (3,'t',1,1000,'2026-10-03 02:00:00','CHECKED',0,'B','CONFIRMED',
                        '2026-11-03 02:00:00','2026-10-03 02:00:00')
                """);
        assertThat(settlements("t", "B", 10)).isEmpty();
        assertThat(settlements("t", "B", 11))
                .singleElement()
                .satisfies(
                        settlement -> {
                            assertThat(settlement.paymentId()).isEqualTo("3");
                            assertThat(settlement.fullyPaidDate()).isEqualTo(LocalDate.of(2026, 11, 3));
                            assertThat(settlement.actualCashDate()).isEqualTo(LocalDate.of(2026, 10, 3));
                            assertThat(settlement.refundedAmount()).isEqualByComparingTo("1000");
                            assertThat(settlement.verifiedPaidAmount()).isEqualByComparingTo("7000");
                        });
    }

    @Test
    void verifiedRecipientCanOwnSettlementWithNoOriginalSellerButQualityBlocksAreRetained() {
        jdbc.update("DELETE FROM order_attribution_snapshot");
        jdbc.update("UPDATE order_sales_order SET owner_employee_code=NULL,region_code=NULL");
        paymentOwner(1, "B", "CONFIRMED");
        paymentOwner(2, "B", "CONFIRMED");
        assertThat(settlements("t", "B", 10))
                .singleElement()
                .satisfies(
                        settlement -> {
                            assertThat(settlement.originalEmployeeCode()).isNull();
                            assertThat(settlement.orderCityCode()).isNull();
                            assertThat(settlement.orderAmount()).isEqualByComparingTo("6000");
                            assertThat(settlement.qualityStatus()).isEqualTo("COMPLETE");
                        });
        jdbc.update("INSERT INTO order_financial_event VALUES('t',1,0,'WRITE_OFF','2026-10-02 01:00:00')");
        assertThat(settlements("t", "B", 10))
                .extracting(OrderPayrollSettlementView::qualityStatus)
                .containsExactly("NON_CASH_SETTLEMENT");
        jdbc.update("INSERT INTO order_attribution_adjustment VALUES('t',1,'PENDING')");
        assertThat(settlements("t", "B", 10))
                .extracting(OrderPayrollSettlementView::qualityStatus)
                .containsExactly("ATTRIBUTION_PENDING");
    }

    @Test
    void batchLinesIncludeMonthSalesOldOrdersPaidThisMonthAndSelectedArchiveOrders() {
        jdbc.update("""
                INSERT INTO order_sales_order(id,tenant_id,order_no,owner_employee_code,region_code,
                    order_status_code,order_date,payable_amount,paid_amount,data_quality_status_code,
                    deleted,source_system_code) VALUES
                 (2,'t','CURRENT','B','CITY-B','CONFIRMED','2026-10-15 02:00:00',1000,0,'COMPLETE',0,'DINGHUOBAO'),
                 (3,'t','ARCHIVE','B','CITY-B','CONFIRMED','2026-08-15 02:00:00',1000,0,'COMPLETE',0,'DINGHUOBAO'),
                 (4,'t','OLD-IRRELEVANT','B','CITY-B','CONFIRMED','2026-08-15 02:00:00',1000,0,'COMPLETE',0,'DINGHUOBAO'),
                 (5,'other','OUTSIDE','B','CITY-B','CONFIRMED','2026-10-15 02:00:00',1000,0,'COMPLETE',0,'DINGHUOBAO')
                """);
        jdbc.update("""
                INSERT INTO order_sales_order_line VALUES
                 (3,'t',2,1,1,'当月订单','BOX',1,1000,0),
                 (4,'t',3,1,1,'历史订单','BOX',1,1000,0),
                 (5,'t',4,1,1,'无关历史订单','BOX',1,1000,0),
                 (6,'other',5,1,1,'其他租户订单','BOX',1,1000,0)
                """);
        var from = LocalDate.of(2026, 10, 1);
        var through = from.withDayOfMonth(31);
        var batch = repository.payrollLinesBatch("t", List.of("ORIGINAL", "NEW", "B"), from, through, List.of(3L, 5L));
        assertThat(batch.get("ORIGINAL")).isEqualTo(repository.payrollLines("t", "ORIGINAL", null, through));
        assertThat(batch.get("NEW")).isEmpty();
        assertThat(batch.get("B")).extracting(OrderPayrollLineView::orderNo).containsExactly("CURRENT", "ARCHIVE");
        assertThat(batch.get("B")).extracting(OrderPayrollLineView::orderAtUtc)
                .containsExactly(LocalDateTime.of(2026, 10, 15, 2, 0), LocalDateTime.of(2026, 8, 15, 2, 0));
    }

    @Test
    void pendingClosingEvidenceIsReturnedToEachApplicableEmployeeAndNoUnrelatedOwner() {
        paymentOwner(1, "OPENING", "CONFIRMED");
        paymentOwner(2, "CLOSING", null);
        var from = LocalDate.of(2026, 10, 1);
        var to = from.withDayOfMonth(31);
        var employees = List.of("ORIGINAL", "OPENING", "CLOSING", "UNRELATED");
        var batch = repository.payrollSettlementsBatch("t", employees, from, to);
        assertThat(batch.keySet()).containsExactlyElementsOf(employees);
        for (var employee : employees) {
            assertThat(batch.get(employee)).isEqualTo(repository.payrollSettlements("t", employee, from, to));
        }
        assertThat(batch.get("ORIGINAL")).singleElement().satisfies(settlement -> {
            assertThat(settlement.qualityStatus()).isEqualTo("PAYMENT_OWNER_PENDING");
            assertThat(settlement.paymentOwnerCode()).isNull();
            assertThat(settlement.lines()).hasSize(2);
        });
        assertThat(batch.get("OPENING")).isEqualTo(batch.get("ORIGINAL"));
        assertThat(batch.get("CLOSING")).isEqualTo(batch.get("ORIGINAL"));
        assertThat(batch.get("UNRELATED")).isEmpty();
    }

    @Test
    void batchAssignsOnlyTheClosingPayerAcrossEmployeeChunksAndIgnoresLaterPayments() {
        paymentOwner(1, "OPENING", "CONFIRMED");
        paymentOwner(2, "CLOSING", "CONFIRMED");
        jdbc.update("""
                INSERT INTO order_payment_record(id,tenant_id,order_id,paid_amount,payment_time,payment_status_code,deleted,
                                                 payment_owner_code,payment_owner_evidence)
                VALUES (3,'t',1,500,'2026-10-01 17:00:00','CHECKED',0,'LATER','CONFIRMED'),
                       (4,'t',1,500,'2026-11-02 04:00:00','CHECKED',0,'LATER','CONFIRMED')
                """);
        var october = LocalDate.of(2026, 10, 1);
        var combined = repository.payrollSettlementsBatch("t", List.of("ORIGINAL", "CLOSING", "OPENING", "LATER"),
                october, october.withDayOfMonth(31));
        assertThat(combined.get("CLOSING")).isEqualTo(settlements("t", "CLOSING", 10)).hasSize(1);
        assertThat(combined.get("ORIGINAL")).isEmpty();
        assertThat(combined.get("OPENING")).isEqualTo(settlements("t", "OPENING", 10)).isEmpty();
        assertThat(combined.get("CLOSING").getFirst().orderAmount()).isEqualByComparingTo("6000");
        assertThat(combined.get("LATER")).isEmpty();
        assertThat(settlements("t", "LATER", 11)).isEmpty();
    }

    @Test
    void exposesSettlementSourceOnlyUnderTheSignedTenantServicePermission() throws Exception {
        var tenant = UUID.randomUUID();
        var user = UUID.randomUUID();
        var scope = "order:payroll:source-read";
        var from = LocalDate.of(2026, 11, 1);
        var to = from.withDayOfMonth(30);
        var store = mock(OrderCostSourceStore.class);
        var service = new OrderCostSourceService(store);
        var endpoint = MockMvcBuilders.standaloneSetup(new OrderCostSourceController(service)).build();
        try {
            TestAuthorizationContext.set(new CallerIdentity(
                    "TENANT", user, tenant, user, null, UUID.randomUUID(), 0, 0, 0,
                    Set.of(), Set.of(scope)));
            assertThatThrownBy(() -> service.cityCollections("HZ", from, to))
                    .isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(() -> service.payrollSettlements("EMP-B", from, to))
                    .isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(() -> service.payrollLinesBatch(new OrderPayrollBatchQuery(List.of("EMP-B"), from, to, List.of())))
                    .isInstanceOf(AuthorizationDeniedException.class);
            TestAuthorizationContext.set(new CallerIdentity(
                    "SERVICE", user, tenant, null, null, UUID.randomUUID(), 0, 0, 0,
                    Set.of(), Set.of()));
            assertThatThrownBy(() -> service.cityCollections("HZ", from, to))
                    .isInstanceOf(AuthorizationDeniedException.class);
            assertThatThrownBy(() -> service.payrollSettlements("EMP-B", from, to))
                    .isInstanceOf(AuthorizationDeniedException.class);
            TestAuthorizationContext.set(new CallerIdentity(
                    "SERVICE", user, tenant, null, null, UUID.randomUUID(), 0, 0, 0,
                    Set.of(), Set.of(scope)));
            assertThatThrownBy(() -> service.payrollSettlements("EMP-B", to, from))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.payrollSettlementsBatch(new OrderPayrollBatchQuery(List.of("EMP-B"), to, from, List.of())))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(store);

            endpoint.perform(get("/api/v1/orders/cost-sources/city-settlements")
                            .param("cityCode", "HZ")
                            .param("from", from.toString())
                            .param("to", to.toString()))
                    .andExpect(status().isOk());
            verify(store).cityCollections(tenant.toString(), "HZ", from, to);
            endpoint.perform(get("/api/v1/orders/cost-sources/payroll-closing-settlements")
                            .param("employeeCode", "EMP-B")
                            .param("from", from.toString())
                            .param("to", to.toString()))
                    .andExpect(status().isOk());
            verify(store).payrollSettlements(tenant.toString(), "EMP-B", from, to);
            endpoint.perform(post("/api/v1/orders/cost-sources/payroll-closing-settlements/batch")
                            .contentType("application/json")
                            .content("""
                                    {"employeeCodes":["EMP-A","EMP-B"],"from":"2026-11-01","to":"2026-11-30"}
                                    """))
                    .andExpect(status().isOk());
            verify(store).payrollSettlementsBatch(tenant.toString(), List.of("EMP-A", "EMP-B"), from, to);
            endpoint.perform(get("/api/v1/orders/cost-sources/payroll-settlements"))
                    .andExpect(status().isNotFound());
            endpoint.perform(post("/api/v1/orders/cost-sources/payroll-settlements/batch"))
                    .andExpect(status().isNotFound());
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    private void paymentOwner(long paymentId, String employee, String evidence) {
        jdbc.update(
                """
                UPDATE order_payment_record SET payment_no=?,payment_owner_code=?,payment_owner_name=?,
                                                payment_owner_evidence=? WHERE tenant_id='t' AND id=?
                """,
                "PAY-" + paymentId, employee, "回款人" + employee, evidence, paymentId);
    }

    private List<OrderPayrollSettlementView> settlements(String tenant, String employee, int month) {
        LocalDate from = LocalDate.of(2026, month, 1);
        return repository.payrollSettlements(tenant, employee, from, from.plusMonths(1).minusDays(1));
    }
}
