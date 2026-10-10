package com.rigour.order.infrastructure.persistence.repository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.*;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class PaymentVoucherListValuesTest {
    @Test void batchesOriginalImageFactsWithinTenantAndRequestedPayments() {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE order_payment_voucher_transaction(tenant_id VARCHAR(36),payment_id BIGINT,voucher_key VARCHAR(512),voucher_amount DECIMAL(18,2),transaction_no VARCHAR(128),evidence_note VARCHAR(1000),voucher_paid_time TIMESTAMP,voucher_paid_time_precision VARCHAR(8))");
        jdbc.execute("INSERT INTO order_payment_voucher_transaction VALUES('a',11,'image1',148.2,'A','proof','2026-08-03 08:45:38','SECOND'),('a',11,'image2',296.4,NULL,NULL,NULL,NULL),('b',11,'secret',999,'SECRET',NULL,NULL,NULL),('a',12,'unrequested',999,'OTHER',NULL,NULL,NULL)");
        var store=new JdbcOrderRegisterStore(jdbc,mock(OrderDataScope.class));
        var result=store.voucherTransactions("a",List.of(11L));
        assertThat(result).containsOnlyKeys(11L);
        var rows=result.get(11L);assertThat(rows).hasSize(2);
        assertThat(rows.getFirst().voucherAmount()).isEqualByComparingTo("148.20");
        assertThat(rows.getFirst().paidTime()).isEqualTo(Instant.parse("2026-08-03T08:45:38Z"));
        assertThat(rows.get(1).voucherAmount()).isEqualByComparingTo("296.40");
        assertThat(rows.getFirst().paidTimePrecision()).isEqualTo("SECOND");
        assertThat(rows.get(1).paidTime()).isNull();assertThat(rows.get(1).transactionNo()).isNull();
        assertThat(store.voucherTransactions("a",List.of())).isEmpty();
        var view=tools.jackson.databind.json.JsonMapper.builder().build().readValue("{\"attachments\":[\"image1\"],\"paidAmount\":444.60,\"paymentTime\":\"2026-09-30T00:00:00Z\"}",com.rigour.order.api.v1.model.OrderRegisterModels.OrderRegisterPaymentView.class);
        var enriched=view.withVoucherTransactions(rows);
        assertThat(enriched.voucherTransactions()).containsExactly(rows.getFirst());
        assertThat(enriched.voucherTransactionNos()).containsExactly("A");
        assertThat(enriched.paidAmount()).isEqualByComparingTo("444.60");
        assertThat(enriched.paymentTime()).isEqualTo(Instant.parse("2026-09-30T00:00:00Z"));
    }
}
