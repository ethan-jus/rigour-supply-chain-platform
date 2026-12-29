package com.rigour.order.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;

import com.rigour.order.api.v1.model.HistorySyncModels.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class DhbSalesReturnsTest {
    private final UUID connector = UUID.randomUUID();
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"));
    private final DhbSalesReturns returns = new DhbSalesReturns(db);
    private final Instant at = Instant.parse("2026-12-03T00:00:00Z");

    @BeforeEach void init() {
        db.execute("CREATE TABLE order_sync_source(tenant_id VARCHAR,connector_id VARCHAR,source_no VARCHAR,customer_id BIGINT,state VARCHAR,group_id VARCHAR)");
        db.execute("CREATE TABLE order_history_member(tenant_id VARCHAR,order_id BIGINT,group_id VARCHAR)");
        db.execute("CREATE TABLE order_sales_order_line(tenant_id VARCHAR,order_id BIGINT,source_line_id VARCHAR,deleted INT)");
        db.update("INSERT INTO order_sales_order_line VALUES ('t',1,'line1',0)");
        db.execute("CREATE TABLE order_manual_sync_protection(tenant_id VARCHAR,connector_id VARCHAR,order_id BIGINT,source_no VARCHAR)");
        db.execute("CREATE TABLE order_sales_order(tenant_id VARCHAR,id BIGINT,customer_id BIGINT,source_system_code VARCHAR,source_order_no VARCHAR,deleted INT,order_status_code VARCHAR,paid_amount DECIMAL)");
        db.execute("""
                CREATE TABLE order_dhb_sales_return(tenant_id VARCHAR,connector_id VARCHAR,return_no VARCHAR,
                    source_no VARCHAR,order_id BIGINT,status_code VARCHAR,returned_at TIMESTAMP,version_at TIMESTAMP,
                    net_amount DECIMAL,items_json VARCHAR,checked_at TIMESTAMP,review_reason VARCHAR,PRIMARY KEY(tenant_id,connector_id,return_no))
                """);
        db.update("INSERT INTO order_sync_source VALUES ('t',?,'DH1',100,'NEW',NULL)",connector.toString());
        db.update("INSERT INTO order_sales_order VALUES ('t',1,100,'DINGHUOBAO','DH1',0,'COMPLETED',41)");
    }

    private SalesReturn document(String no, String status, Instant version) {
        var item = new ReturnItem("DH1","line1","sku1",BigDecimal.ONE,BigDecimal.TEN,BigDecimal.ONE,BigDecimal.TEN);
        return new SalesReturn(connector,no,status,at,version,BigDecimal.TEN,List.of(item));
    }

    @Test void duplicateStaleAndCancelledVersionsNeverPostFunds() {
        var doc = document("TH1","refunded",at);
        assertThat(returns.save("t",doc).state()).isEqualTo("APPLIED");
        assertThat(returns.save("t",doc).state()).isEqualTo("UNCHANGED");
        assertThatThrownBy(() -> returns.save("t",document("TH1","cancelled",at)))
                .isInstanceOf(IllegalStateException.class);
        returns.save("t",document("TH1","cancelled",at.plusSeconds(2)));
        returns.save("t",doc);
        assertThat(db.queryForList("SELECT status_code FROM order_dhb_sales_return",String.class))
                .containsExactly("cancelled");
        assertThat(db.queryForObject("SELECT paid_amount FROM order_sales_order",Integer.class)).isEqualTo(41);
        assertThat(returns.save("other",doc).state()).isEqualTo("REVIEW");
    }

    @Test void missingLineRequiresReviewWithoutReducingBalance() {
        db.update("UPDATE order_sales_order_line SET deleted=1");
        assertThat(returns.save("t",document("TH1","refunded",at)).state()).isEqualTo("REVIEW");
        assertThat(db.queryForObject("SELECT paid_amount FROM order_sales_order",Integer.class)).isEqualTo(41);
    }

    @Test void boundOrderRequiresUniqueMappingAndCanBeResolvedOnReplay() {
        var doc = document("TH1","refunded",at);
        db.update("UPDATE order_sync_source SET state='BOUND',group_id='grp'");
        assertThat(returns.save("t",doc).state()).isEqualTo("REVIEW");
        db.update("INSERT INTO order_history_member VALUES('t',1,'grp')");
        assertThat(returns.recheck("t",connector).state()).isEqualTo("APPLIED");
        assertThat(returns.save("t",doc).state()).isEqualTo("UNCHANGED");
        db.update("INSERT INTO order_manual_sync_protection VALUES ('t',?,1,'DH1')",connector.toString());
        assertThat(returns.save("t",document("TH2","refunded",at)).state()).isEqualTo("REVIEW");
    }
}
