package com.rigour.analytics;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import static org.assertj.core.api.Assertions.*;

import com.rigour.analytics.api.controller.StoreLinkBasisController;
import com.rigour.analytics.infrastructure.persistence.repository.JdbcStoreLinkBasis;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class StoreLinkBasisTest {
    private final UUID tenant = UUID.randomUUID();
    private final FactIds ids = new FactIds(List.of(11L,12L),List.of(22L));
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + tenant + ";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
    private final StoreLinkBasisController endpoint = new StoreLinkBasisController(
            new JdbcStoreLinkBasis(new NamedParameterJdbcTemplate(db)));

    private void caller(String scope,String service,Set<String> actions) {
        var id = UUID.nameUUIDFromBytes(("service:" + service).getBytes(StandardCharsets.UTF_8));
        TestAuthorizationContext.set(new CallerIdentity(scope,id,tenant,"TENANT".equals(scope) ? id : null,null,UUID.randomUUID(),
                0,0,0,Set.of(),actions));
    }
    @AfterEach void clear() { TestAuthorizationContext.clear(); }

    @Test void onlyOrderServiceWithExplicitPermissionAndBoundedIds() {
        caller("TENANT",ORDER_SERVICE,Set.of(BASIS_READ));
        assertThatThrownBy(() -> endpoint.read(ids)).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE","other",Set.of(BASIS_READ));
        assertThatThrownBy(() -> endpoint.read(ids)).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE",ORDER_SERVICE,Set.of());
        assertThatThrownBy(() -> endpoint.read(ids)).isInstanceOf(AuthorizationDeniedException.class);
        caller("SERVICE",ORDER_SERVICE,Set.of(BASIS_READ));
        assertThatThrownBy(() -> endpoint.read(new FactIds(Collections.nCopies(1001,1L),List.of())))
                .isInstanceOf(RequestValidationException.class);
    }

    @Test void existingFactsStaySeparateAndAreNeverFilledFromCurrentAssignments() {
        caller("SERVICE",ORDER_SERVICE,Set.of(BASIS_READ));
        db.execute("CREATE TABLE bi_sales_order_fact(tenant_id VARCHAR,order_id BIGINT,department_basis VARCHAR,"
                + "payable_amount DECIMAL,owner_staff_code VARCHAR,deleted INT)");
        db.execute("CREATE TABLE bi_sales_payment_fact(tenant_id VARCHAR,payment_id BIGINT,department_basis VARCHAR,"
                + "paid_amount DECIMAL,owner_staff_code VARCHAR,deleted INT)");
        db.update("INSERT INTO bi_sales_order_fact VALUES(?,11,'ASSIGNMENT',110,'E1',0),(?,11,'OTHER',4,'E9',0),"
                + "(?,12,'ASSIGNMENT',120,'E1',1),(?,13,'ASSIGNMENT',80,'E1',0)",
                tenant.toString(),UUID.randomUUID().toString(),tenant.toString(),tenant.toString());
        db.update("INSERT INTO bi_sales_payment_fact VALUES(?,22,'REVIEW',30,'E2',0)",tenant.toString());
        var result = endpoint.read(ids);
        assertThat(result.orders()).extracting(Fact::basis).containsExactly("ASSIGNMENT");
        assertThat(result.payments()).extracting(Fact::basis).containsExactly("REVIEW");
        assertThat(result.payments().getFirst().employee()).isEqualTo("E2");
        assertThat(endpoint.read(new FactIds(List.of(),List.of())).orders()).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM bi_sales_order_fact",Integer.class)).isEqualTo(4);
    }
}
