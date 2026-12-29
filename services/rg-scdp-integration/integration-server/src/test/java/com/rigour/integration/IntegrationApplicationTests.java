package com.rigour.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.rigour.integration.api.v1.model.DhbApiModels.ConnectorCommand;
import com.rigour.integration.api.v1.model.DhbApiModels.CachedOrderFacts;
import com.rigour.integration.api.v1.model.DhbApiModels.ConnectorView;
import com.rigour.integration.api.v1.model.DhbApiModels.FieldMappingCommand;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncRunCommand;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncTargetView;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncTaskCommand;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncTaskView;
import com.rigour.integration.application.port.out.CrmCustomerAttributionClient;
import com.rigour.integration.application.port.out.DhbClient;
import com.rigour.integration.application.port.out.DhbClient.ConnectionTestResult;
import com.rigour.integration.application.port.out.DhbIntegrationStore;
import com.rigour.integration.application.port.out.DhbSyncStore;
import com.rigour.integration.application.port.out.HrDhbStaffSyncClient;
import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.integration.application.service.dhb.DhbOrderSyncService;
import com.rigour.integration.application.service.dhb.DhbIntegrationService;
import com.rigour.integration.infrastructure.media.ProductMediaSyncWorker;
import com.rigour.integration.infrastructure.persistence.IntegrationUuidCodec;
import com.rigour.integration.infrastructure.persistence.entity.DhbConnectorEntity;
import com.rigour.integration.infrastructure.persistence.entity.ExternalObjectMappingEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationOrderMirrorEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationOutboxEventEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationRawLandingEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationSyncCheckpointEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationSyncLogEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationSyncRunEntity;
import com.rigour.integration.infrastructure.persistence.entity.IntegrationSyncTaskEntity;
import com.rigour.integration.infrastructure.persistence.mapper.DhbConnectorMapper;
import com.rigour.integration.infrastructure.persistence.mapper.ExternalObjectMappingMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationOrderMirrorMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationOutboxEventMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationRawLandingMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationSyncCheckpointMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationSyncLogMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationSyncRunMapper;
import com.rigour.integration.infrastructure.persistence.mapper.IntegrationSyncTaskMapper;
import com.rigour.order.api.v1.model.FundDocumentCommand;
import com.rigour.order.api.v1.model.FundDocumentDetailView;
import com.rigour.order.api.v1.model.SalesOrderCommand;
import com.rigour.order.api.v1.model.SalesOrderDetailView;
import com.rigour.order.api.v1.model.SalesOrderLineCommand;
import com.rigour.order.api.v1.model.SalesOrderLineView;
import com.rigour.order.api.v1.model.SalesOrderSourceProjectionCommand;
import com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand;
import com.rigour.order.api.v1.model.SalesPaymentRecordCommand;
import com.rigour.order.api.v1.model.SalesPaymentRecordDetailView;
import com.rigour.order.api.v1.model.SalesRefundRecordCommand;
import com.rigour.order.api.v1.model.SalesRefundRecordDetailView;
import com.rigour.order.api.v1.model.SalesShipmentCommand;
import com.rigour.order.api.v1.model.SalesShipmentDetailView;
import com.rigour.order.api.v1.model.SalesShipmentLineView;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class IntegrationApplicationTests {

    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_integration")
                    .withUsername("rigour_integration_test")
                    .withPassword("rigour_integration_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
        registry.add(
                "spring.flyway.locations", () -> "classpath:db/migration,classpath:db/testdata");
        registry.add("rigour.integration.product-media.cos.region", () -> "ap-beijing");
        registry.add("rigour.integration.product-media.cos.bucket", () -> "rigour-test-1250000000");
        registry.add("rigour.integration.product-media.cos.secret-id", () -> "test-secret-id");
        registry.add("rigour.integration.product-media.cos.secret-key", () -> "test-secret-key");
    }

    @Autowired private Flyway flyway;

    @Autowired private DhbIntegrationStore store;

    @Autowired private DhbSyncStore syncStore;

    @Autowired private DhbIntegrationService integrationService;

    @Autowired private DhbConnectorMapper connectorMapper;

    @Autowired private IntegrationSyncTaskMapper syncTaskMapper;

    @Autowired private IntegrationSyncRunMapper syncRunMapper;

    @Autowired private IntegrationRawLandingMapper rawLandingMapper;

    @Autowired private IntegrationOrderMirrorMapper orderMirrorMapper;

    @Autowired private IntegrationOutboxEventMapper outboxEventMapper;

    @Autowired private ExternalObjectMappingMapper externalObjectMappingMapper;

    @Autowired private IntegrationSyncCheckpointMapper checkpointMapper;

    @Autowired private IntegrationSyncLogMapper syncLogMapper;

    @MockitoBean private ProductMediaSyncWorker productMediaSyncWorker;

    @BeforeEach
    void resetOnlyDisposableTestDatabase() throws java.sql.SQLException {
        // 工作线程独立提交，不能依赖测试线程事务回滚；逐用例恢复完整迁移夹具。
        // 明确校验一次性容器 URL，绝不清理共享 DEV 或外部数据库。
        try (var connection = flyway.getConfiguration().getDataSource().getConnection()) {
            assertThat(connection.getMetaData().getURL()).isEqualTo(MYSQL.getJdbcUrl());
        }
        Flyway disposable =
                Flyway.configure()
                        .configuration(flyway.getConfiguration())
                        .cleanDisabled(false)
                        .load();
        disposable.clean();
        disposable.migrate();
    }

    @Autowired
    private com.rigour.integration.application.port.out.AnalyticsSourceSnapshotStore sourceSnapshot;

    @Test
    void sourceSnapshotContractUsesOnlyKnownTenantDatasets() {
        String emptyTenant = java.util.UUID.randomUUID().toString();
        for (String dataset :
                java.util.List.of(
                        "INTEGRATION_FEISHU_IMPORT_BATCH",
                        "INTEGRATION_FEISHU_IMPORT_RAW_ROW",
                        "INTEGRATION_FEISHU_ONLINE_CAPTURE",
                        "INTEGRATION_RAW_LANDING")) {
            var page = sourceSnapshot.page(emptyTenant, dataset, "");
            org.assertj.core.api.Assertions.assertThat(page.items()).isEmpty();
            org.assertj.core.api.Assertions.assertThat(page.version())
                    .isEqualTo(sourceSnapshot.version(emptyTenant, dataset));
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> sourceSnapshot.page(emptyTenant, "iam_user", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void analyticsRawVersionIgnoresProcessingRetriesButTracksProjectedFacts() {
        UUID tenant = UUID.randomUUID();
        var row = new IntegrationRawLandingEntity();
        row.id=IntegrationUuidCodec.encode(UUID.randomUUID()); row.tenantId=IntegrationUuidCodec.encode(tenant);
        row.connectorId=IntegrationUuidCodec.encode(UUID.randomUUID()); row.sourceSystem="DHB";
        row.sourceObjectType="SALES_ORDER"; row.sourceId="DH.VERSION"; row.payloadJson="{}";
        row.payloadChecksum="0".repeat(64); row.receivedAt=java.time.LocalDateTime.of(2026,12,1,0,0);
        row.landingStatus="RECEIVED"; row.attempts=0; row.version=0L;
        rawLandingMapper.insert(row);
        String before=sourceSnapshot.version(tenant.toString(),"INTEGRATION_RAW_LANDING");
        var initial=sourceSnapshot.page(tenant.toString(),"INTEGRATION_RAW_LANDING","").items();
        row.processedAt=row.receivedAt.plusHours(1); row.lastAttemptAt=row.processedAt;
        row.attempts=1; row.version=1L; rawLandingMapper.updateById(row);
        assertThat(sourceSnapshot.version(tenant.toString(),"INTEGRATION_RAW_LANDING")).isEqualTo(before);
        assertThat(sourceSnapshot.page(tenant.toString(),"INTEGRATION_RAW_LANDING","").items()).isEqualTo(initial);
        row.sourceId="DH.VERSION-CHANGED"; rawLandingMapper.updateById(row);
        assertThat(sourceSnapshot.version(tenant.toString(),"INTEGRATION_RAW_LANDING")).isNotEqualTo(before);
        String changed=sourceSnapshot.version(tenant.toString(),"INTEGRATION_RAW_LANDING");
        row.receivedAt=row.receivedAt.plusDays(1); rawLandingMapper.updateById(row);
        assertThat(sourceSnapshot.version(tenant.toString(),"INTEGRATION_RAW_LANDING")).isNotEqualTo(changed);
    }

    @Test
    void contextLoadsAndMigratesIntegrationSchema() {
        assertThat(flyway.info().applied())
                .extracting(info -> info.getVersion().getVersion())
                .contains("1", "2", "3", "4", "11", "12", "13");
        // db/testdata 的 V10.5 固定提供一条历史批次，用于验证 V11 来源追溯，不能当成空库。
        assertThat(syncRunMapper.selectCount(Wrappers.<IntegrationSyncRunEntity>query()))
                .isEqualTo(1L);
        assertThat(
                        syncRunMapper.selectById(
                                        IntegrationUuidCodec.encode(
                                                UUID.fromString(
                                                        "40000000-0000-0000-0000-000000000001")))
                                .status)
                .isEqualTo("SUCCEEDED");
        assertThat(rawLandingMapper.selectCount(Wrappers.<IntegrationRawLandingEntity>query()))
                .isGreaterThanOrEqualTo(0L);
        assertThat(orderMirrorMapper.selectCount(Wrappers.<IntegrationOrderMirrorEntity>query()))
                .isGreaterThanOrEqualTo(0L);
        assertThat(outboxEventMapper.selectCount(Wrappers.<IntegrationOutboxEventEntity>query()))
                .isGreaterThanOrEqualTo(0L);
        assertThat(checkpointMapper.selectCount(Wrappers.<IntegrationSyncCheckpointEntity>query()))
                .isGreaterThanOrEqualTo(0L);
    }

    @Test
    void v11DoesNotInferHistoricalProvenanceFromReboundTask() {
        UUID ambiguousTenant = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID currentConnector = UUID.fromString("20000000-0000-0000-0000-000000000002");
        UUID singleTenant = UUID.fromString("10000000-0000-0000-0000-000000000002");
        UUID singleConnector = UUID.fromString("20000000-0000-0000-0000-000000000003");

        assertThat(connectorIdFromTask(ambiguousTenant, "HISTORY_REBOUND"))
                .isEqualTo(currentConnector);
        assertThat(connectorIdFromRawLanding(ambiguousTenant, "HIST-REBOUND")).isNull();
        assertThat(connectorIdFromOrderMirror(ambiguousTenant, "HIST-REBOUND")).isNull();

        assertThat(connectorIdFromRawLanding(singleTenant, "HIST-SINGLE"))
                .isEqualTo(singleConnector);
        assertThat(connectorIdFromOrderMirror(singleTenant, "HIST-SINGLE"))
                .isEqualTo(singleConnector);
    }

    @Test
    void persistsConnectorTaskAndFieldMappingWithTenantBoundary() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID actor = UUID.randomUUID();

        ConnectorView connector =
                store.createConnector(
                        tenantA,
                        actor,
                        new ConnectorCommand(
                                "DHB_MAIN",
                                "订货宝主连接",
                                "https://open.dhb.example",
                                "env://DHB_TEST",
                                "ACTIVE",
                                0));
        store.recordConnectionTest(
                tenantA,
                actor,
                connector.id(),
                ConnectionTestResult.failure("DHB_AUTH_FAILED", "认证失败"));
        store.saveFieldMapping(
                tenantA,
                actor,
                null,
                new FieldMappingCommand(
                        connector.id(), "orderId", "sourceOrderId", "DIRECT", true, 0));

        assertThat(store.connectors(tenantA)).extracting(ConnectorView::code).contains("DHB_MAIN");
        assertThat(store.connectors(tenantB)).isEmpty();
        List<SyncTaskView> defaultTasks = store.syncTasks(tenantA);
        assertThat(defaultTasks)
                .extracting(SyncTaskView::code)
                .containsExactlyInAnyOrder(
                        "DHB_ORDER_DEFAULT",
                        "DHB_PRODUCT_MASTER_DEFAULT",
                        "DHB_SUPPLY_CHAIN_DEFAULT",
                        "DHB_CRM_MASTER_DEFAULT",
                        "DHB_BUSINESS_DICTIONARY_DEFAULT");
        assertThat(defaultTasks)
                .filteredOn(task -> "ORDER".equals(task.objectType()))
                .singleElement()
                .satisfies(
                        task -> {
                            assertThat(task.connectorId()).isEqualTo(connector.id());
                            assertThat(task.code()).isEqualTo("DHB_ORDER_DEFAULT");
                            assertThat(task.objectType()).isEqualTo("ORDER");
                            assertThat(task.status()).isEqualTo("IDLE");
                        });
        assertThatThrownBy(
                        () ->
                                store.createSyncTask(
                                        tenantA,
                                        actor,
                                        new SyncTaskCommand(
                                                connector.id(),
                                                "ORDER_PULL",
                                                "ORDER",
                                                "IDLE",
                                                null,
                                                0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只允许一个ORDER同步任务");
        assertThat(store.fieldMappings(tenantA, connector.id())).hasSize(1);
        assertThat(connectorRow(tenantA, connector.id()).credentialStatus).isEqualTo("INVALID");
        assertThatThrownBy(() -> store.fieldMappings(tenantB, connector.id()))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
    }

    @Test
    void discoversOnlyEnabledOrderTasksWithActiveConnectorsAcrossTenants() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID actor = UUID.randomUUID();

        ConnectorView activeConnector =
                store.createConnector(
                        tenantA,
                        actor,
                        new ConnectorCommand(
                                "DHB_DISCOVERY_ACTIVE",
                                "启用连接",
                                "https://open.dhb.example",
                                "env://DHB_DISCOVERY_ACTIVE",
                                "ACTIVE",
                                0));
        var activeOrderTask = orderTaskFor(tenantA, activeConnector.id());

        ConnectorView disabledConnector =
                store.createConnector(
                        tenantB,
                        actor,
                        new ConnectorCommand(
                                "DHB_DISCOVERY_DISABLED",
                                "禁用连接",
                                "https://open.dhb.example",
                                "env://DHB_DISCOVERY_DISABLED",
                                "DISABLED",
                                0));
        var disabledConnectorTask = orderTaskFor(tenantB, disabledConnector.id());

        ConnectorView disabledTaskConnector =
                store.createConnector(
                        tenantA,
                        actor,
                        new ConnectorCommand(
                                "DHB_DISCOVERY_DISABLED_TASK",
                                "禁用任务连接",
                                "https://open.dhb.example",
                                "env://DHB_DISCOVERY_DISABLED_TASK",
                                "ACTIVE",
                                0));
        var disabledTask = orderTaskFor(tenantA, disabledTaskConnector.id());
        updateTask(disabledTask.id(), "enabled", 0);

        ConnectorView productConnector =
                store.createConnector(
                        tenantA,
                        actor,
                        new ConnectorCommand(
                                "DHB_DISCOVERY_PRODUCT",
                                "商品连接",
                                "https://open.dhb.example",
                                "env://DHB_DISCOVERY_PRODUCT",
                                "ACTIVE",
                                0));
        var productOrderTask = orderTaskFor(tenantA, productConnector.id());
        updateTask(productOrderTask.id(), "enabled", 0);
        var productTask =
                store.createSyncTask(
                        tenantA,
                        actor,
                        new SyncTaskCommand(
                                productConnector.id(),
                                "PRODUCT_ACTIVE",
                                "PRODUCT",
                                "IDLE",
                                null,
                                0));

        ConnectorView pausedConnector =
                store.createConnector(
                        tenantA,
                        actor,
                        new ConnectorCommand(
                                "DHB_DISCOVERY_PAUSED",
                                "暂停连接",
                                "https://open.dhb.example",
                                "env://DHB_DISCOVERY_PAUSED",
                                "ACTIVE",
                                0));
        var pausedTask = orderTaskFor(tenantA, pausedConnector.id());
        updateTask(pausedTask.id(), "task_status", "PAUSED");

        List<SyncTargetView> targets = store.activeOrderSyncTargets();
        List<SyncTargetView> configuredTargets = store.configuredOrderSyncTargets();

        assertThat(targets).extracting(SyncTargetView::taskId).contains(activeOrderTask.id());
        assertThat(targets)
                .extracting(SyncTargetView::taskId)
                .doesNotContain(
                        disabledConnectorTask.id(),
                        disabledTask.id(),
                        productOrderTask.id(),
                        productTask.id(),
                        pausedTask.id());
        assertThat(configuredTargets)
                .extracting(SyncTargetView::taskId)
                .contains(
                        activeOrderTask.id(),
                        disabledTask.id(),
                        productOrderTask.id(),
                        pausedTask.id())
                .doesNotContain(disabledConnectorTask.id(), productTask.id());
    }

    @Test
    void manuallyPullsOrdersIntoRawMirrorAndOutboxIdempotently() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView connector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_SYNC",
                                "订货宝同步",
                                "https://erp.dhb168.example/home/index/erpIndex",
                                "env://RIGOUR_DHB_TEST",
                                "ACTIVE",
                                0));
        var task = orderTaskFor(tenant, connector.id());

        Instant from = Instant.parse("2026-08-04T00:00:00Z");
        Instant to = Instant.parse("2026-08-04T01:00:00Z");
        DhbClient.OrderSummary first = order("DHB-1", "12.50");
        DhbClient.OrderSummary second = order("DHB-2", "8.00");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            return query.page().begin() == 0
                                    ? new DhbClient.Page<>(query.page(), 2, List.of(first))
                                    : new DhbClient.Page<>(query.page(), 2, List.of(second));
                        });
        when(client.getOrderContent(any(), any()))
                .thenAnswer(invocation -> orderDetail(invocation.getArgument(1)));
        stubEmptyDependentOrderFeeds(client);
        seedOrderProjectionMappings(tenant, connector.id());

        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        FakeOrderProjectionClient orderProjection = new FakeOrderProjectionClient();
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore, client, orderProjection, new FakeHrDhbStaffSyncClient());

        var result = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.fetchedCount()).isEqualTo(2);
        assertThat(result.acceptedCount()).isEqualTo(2);
        assertThat(orderProjection.created).isEqualTo(2);
        assertThat(orderProjection.rows.values())
                .extracting(SalesOrderDetailView::ownerEmployeeCode)
                .containsOnly("RY202608220001");
        assertThat(orderProjection.rows.values())
                .extracting(SalesOrderDetailView::ownerEmployeeNameSnapshot)
                .containsOnly("刘彦");
        assertThat(rawLandingCount(tenant)).isEqualTo(4L);
        assertThat(orderMirrorCount(tenant)).isEqualTo(2L);
        assertThat(outboxEventCount(tenant)).isEqualTo(2L);
        assertThat(externalMappingCount(tenant, "SALES_ORDER")).isEqualTo(2L);
        assertThat(checkpoint(tenant, task.id()).cursorValue).isEqualTo(to.toString());

        var repeated = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(repeated.status()).isEqualTo("SUCCEEDED");
        assertThat(repeated.acceptedCount()).isZero();
        assertThat(repeated.duplicateCount()).isEqualTo(2);
        assertThat(orderProjection.created).isEqualTo(2);
        assertThat(rawLandingCount(tenant)).isEqualTo(4L);
        assertThat(outboxEventCount(tenant)).isEqualTo(2L);
    }

    @Test
    void retiringStaffSyncReleasesOnlyItsJobsAndKeepsTheirHistory() throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            String tenant = UUID.randomUUID().toString();
            try (var insert = connection.prepareStatement("""
                    INSERT INTO integration_dhb_page_job
                        (tenant_id,job_id,connector_id,scope,status,stage,active_slot,started_at,heartbeat_at)
                    VALUES (?,?,? ,?,'RUNNING','fixture',1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                    """)) {
                for (String scope : List.of("SALESPERSON", "BUSINESS_CHAIN")) {
                    insert.setString(1, tenant);
                    insert.setString(2, UUID.randomUUID().toString());
                    insert.setString(3, UUID.randomUUID().toString());
                    insert.setString(4, scope);
                    insert.executeUpdate();
                }
            }
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.ClassPathResource("db/migration/V36__retire_dhb_staff_sync_jobs.sql"));
            try (var select = connection.prepareStatement("""
                    SELECT scope,status,active_slot,finished_at
                    FROM integration_dhb_page_job WHERE tenant_id=? ORDER BY scope
                    """)) {
                select.setString(1, tenant);
                try (var rows = select.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("scope")).isEqualTo("BUSINESS_CHAIN");
                    assertThat(rows.getString("status")).isEqualTo("RUNNING");
                    assertThat(rows.getInt("active_slot")).isEqualTo(1);
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString("scope")).isEqualTo("SALESPERSON");
                    assertThat(rows.getString("status")).isEqualTo("FAILED");
                    assertThat(rows.getObject("active_slot")).isNull();
                    assertThat(rows.getObject("finished_at")).isNotNull();
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    @Test
    void orderSyncUsesOnlyLocalCustomerRegionAndRepairsBlankRegion() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView connector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_AREA_SYNC",
                                "订货宝地区同步",
                                "https://area-sync.dhb.example",
                                "env://DHB_AREA_SYNC",
                                "ACTIVE",
                                0));
        var task = orderTaskFor(tenant, connector.id());

        // CRM 地区的内部对象是编码而非数字ID：ACTIVE 映射允许只登记 internalObjectNo。
        int accepted =
                store.saveExternalObjectMappings(
                        tenant,
                        actor,
                        List.of(
                                new com.rigour.integration.api.v1.model.DhbApiModels
                                        .ExternalObjectMappingCommand(
                                        connector.id(),
                                        "DHB",
                                        "CUSTOMER_AREA",
                                        "AREA-1",
                                        "武汉",
                                        "CRM",
                                        "CUSTOMER_AREA",
                                        null,
                                        "CUSAREA-WH",
                                        "ACTIVE",
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        "CRM订货宝归属地区同步映射")));
        assertThat(accepted).isEqualTo(1);
        seedOrderProjectionMappings(tenant, connector.id());

        Instant from = Instant.parse("2026-08-04T00:00:00Z");
        Instant to = Instant.parse("2026-08-04T01:00:00Z");
        DhbClient.OrderSummary areaOrder = order("DHB-AREA-1", "12.50");
        DhbClient.OrderSummary fallbackOrder = order("DHB-AREA-2", "12.50");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            return query.page().begin() == 0
                                    ? new DhbClient.Page<>(query.page(), 2, List.of(areaOrder))
                                    : new DhbClient.Page<>(query.page(), 2, List.of(fallbackOrder));
                        });
        when(client.getOrderContent(any(), any()))
                .thenAnswer(
                        invocation -> {
                            String orderNo = invocation.getArgument(1);
                            return "DHB-AREA-1".equals(orderNo)
                                    ? orderDetailWithArea(orderNo, "AREA-1")
                                    : orderDetail(orderNo);
                        });
        stubEmptyDependentOrderFeeds(client);

        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        FakeOrderProjectionClient orderProjection = new FakeOrderProjectionClient();
        CrmCustomerAttributionClient attribution = (serviceCaller, customerId) -> "CUSAREA-FALLBACK";
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore,
                        client,
                        orderProjection,
                        null,
                        new FakeHrDhbStaffSyncClient(),
                        null,
                        3,
                        null,
                        null,
                        attribution);

        var result = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.acceptedCount()).isEqualTo(2);
        assertThat(orderProjection.rows.values())
                .extracting(SalesOrderDetailView::regionCode)
                .containsExactlyInAnyOrder("CUSAREA-FALLBACK", "CUSAREA-FALLBACK");
        assertThat(
                        syncLogMapper.selectList(
                                Wrappers.<IntegrationSyncLogEntity>query()
                                        .eq("tenant_id", IntegrationUuidCodec.encode(tenant))
                                        .eq("error_code", "DHB_ORDER_REGION_FROM_CUSTOMER")))
                .hasSize(2);

        SalesOrderDetailView areaRow =
                orderProjection.rows.values().stream()
                        .filter(row -> "DHB-AREA-1".equals(row.sourceOrderNo()))
                        .findFirst()
                        .orElseThrow();
        orderProjection.blankRegionAndSubmit(areaRow.id());
        assertThat(orderProjection.salesOrder(caller, areaRow.id()).regionCode()).isNull();

        var repaired = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(repaired.status()).isEqualTo("SUCCEEDED");
        assertThat(orderProjection.salesOrder(caller, areaRow.id()).regionCode())
                .isEqualTo("CUSAREA-FALLBACK");
    }

    @Test
    void missingOrderSalespersonDefaultsToVerifiedCityManagerAndWritesReason() {
        UUID tenant=UUID.randomUUID(),actor=UUID.randomUUID();
        var connector=store.createConnector(tenant,actor,new ConnectorCommand("CITY_DEFAULT","城市默认归属","https://city.dhb.example","env://CITY_DEFAULT","ACTIVE",0));
        seedOrderProjectionMappings(tenant,connector.id());
        var attribution=mock(CrmCustomerAttributionClient.class);
        when(attribution.regionCode(any(),org.mockito.ArgumentMatchers.anyLong())).thenReturn("CUSAREA-SHENYANG");
        when(attribution.cityManager(any(),org.mockito.ArgumentMatchers.anyLong())).thenReturn(new com.rigour.merchant.api.v1.model.CustomerCityManagerView(
                tenant.toString(),1L,"CITY-MANAGER","城市负责人",22L,"沈阳市","订单业务员未设置，按沈阳市城市负责人默认归属"));
        var worker=new DhbOrderSyncService(syncStore,mock(DhbClient.class),new FakeOrderProjectionClient(),null,
                new FakeHrDhbStaffSyncClient(),null,3,null,null,attribution);
        var fields=new LinkedHashMap<String,Object>(orderDetail("DHB-CITY").attributes());
        fields.put("SalesmanName",""); fields.put("SalesmanID","0");
        var command=worker.orderReconciliationPreview(tenant,connector.id()).apply(order("DHB-CITY","12.50"),
                new DhbClient.OrderDetail("DHB-CITY","pending",new BigDecimal("12.50"),fields));
        assertThat(command.ownerEmployeeCode()).isEqualTo("CITY-MANAGER");
        assertThat(command.remark()).contains("城市负责人默认归属").doesNotContain("null");
        worker.orderReconciliationPreview(tenant,connector.id()).apply(order("DHB-ASSIGNED","12.50"),orderDetail("DHB-ASSIGNED"));
        org.mockito.Mockito.verify(attribution,org.mockito.Mockito.times(1)).cityManager(any(),org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void changedOrderKeepsCityDefaultExplanationWithoutDuplicatingIt() {
        UUID tenant=UUID.randomUUID(),actor=UUID.randomUUID();
        var connector=store.createConnector(tenant,actor,new ConnectorCommand("CITY_RETRY","城市归属重试","https://city-retry.dhb.example","env://CITY_RETRY","ACTIVE",0));
        var task=orderTaskFor(tenant,connector.id());
        seedOrderProjectionMappings(tenant,connector.id());
        var attribution=mock(CrmCustomerAttributionClient.class);
        when(attribution.regionCode(any(),org.mockito.ArgumentMatchers.anyLong())).thenReturn("CUSAREA-SHENYANG");
        String reason="订货宝订单未设置业务员，按沈阳市城市负责人默认归属：城市负责人";
        when(attribution.cityManager(any(),org.mockito.ArgumentMatchers.anyLong())).thenReturn(new com.rigour.merchant.api.v1.model.CustomerCityManagerView(
                tenant.toString(),1L,"CITY-MANAGER","城市负责人",22L,"沈阳市",reason));
        var fields=new LinkedHashMap<String,Object>(orderDetail("DHB-CITY-RETRY").attributes());
        fields.put("SalesmanName","");fields.put("SalesmanID","0");fields.put("OrderRemark","");
        var client=mock(DhbClient.class);
        when(client.getOrders(any(),any())).thenAnswer(invocation->{
            DhbClient.OrderQuery q=invocation.getArgument(1);
            return new DhbClient.Page<>(q.page(),1,q.page().begin()==0?List.of(order("DHB-CITY-RETRY","12.50")):List.of());
        });
        when(client.getOrderContent(any(),any())).thenAnswer(invocation->new DhbClient.OrderDetail("DHB-CITY-RETRY","pending",new BigDecimal("12.50"),new LinkedHashMap<>(fields)));
        var projection=new FakeOrderProjectionClient();
        var worker=new DhbOrderSyncService(syncStore,client,projection,null,new FakeHrDhbStaffSyncClient(),null,3,null,null,attribution);
        var caller=new CallerIdentity("TENANT",actor,tenant,actor,null,UUID.randomUUID(),0,0,0,Set.of(),Set.of("integration:dhb:write"));
        var command=new SyncRunCommand(Instant.parse("2026-08-04T00:00:00Z"),Instant.parse("2026-08-04T01:00:00Z"),null,null,null,"SALES_ORDER");
        assertThat(worker.runOrderPull(caller,task.id(),command,10).rejectedCount()).isZero();
        assertThat(projection.rows.values().iterator().next().remark()).contains(reason);
        fields.put("OrderRemark","来源更新后的业务备注");
        for(int retry=0;retry<2;retry++) {
            assertThat(worker.runOrderPull(caller,task.id(),command,10).rejectedCount()).isZero();
            var saved=projection.rows.values().iterator().next();
            assertThat(saved.ownerEmployeeCode()).isEqualTo("CITY-MANAGER");
            assertThat(saved.remark()).contains("来源更新后的业务备注",reason);
            assertThat(saved.remark().indexOf(reason)).isEqualTo(saved.remark().lastIndexOf(reason));
        }
        org.mockito.Mockito.verify(attribution,org.mockito.Mockito.times(1)).cityManager(any(),org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void defaultOrderPullUsesCheckpointBootstrapWindow() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView connector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_FULL_DEFAULT",
                                "订货宝默认全量",
                                "https://full-default.dhb.example",
                                "env://DHB_FULL_DEFAULT",
                                "ACTIVE",
                                0));
        var task = orderTaskFor(tenant, connector.id());

        DhbClient.OrderSummary source = order("DHB-FULL-1", "12.50");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            assertThat(query.orderStatus()).isEqualTo("all");
                            assertThat(query.createdWindow()).isNull();
                            assertThat(query.updatedWindow()).isNotNull();
                            assertThat(query.updatedWindow().from())
                                    .isBefore(query.updatedWindow().to());
                            assertThat(query.exceptionStatus()).isEqualTo("all");
                            assertThat(query.apiStatus()).isEqualTo("all");
                            return new DhbClient.Page<>(
                                    query.page(),
                                    1,
                                    query.page().begin() == 0 ? List.of(source) : List.of());
                        });
        when(client.getOrderContent(any(), any()))
                .thenAnswer(invocation -> orderDetail(invocation.getArgument(1)));
        stubEmptyDependentOrderFeeds(client);
        doAnswer(
                        invocation -> {
                            DhbClient.ShipmentQuery query = invocation.getArgument(1);
                            assertThat(query.createdWindow()).isNull();
                            assertThat(query.updatedWindow()).isNotNull();
                            assertThat(query.isApi()).isIn("F", "T");
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        })
                .when(client)
                .getShipments(any(), any());
        doAnswer(
                        invocation -> {
                            DhbClient.ReceiptQuery query = invocation.getArgument(1);
                            // 旧收款单晚修改也必须被发现，不能再交集创建时间窗口。
                            assertThat(query.createdWindow()).isNull();
                            assertThat(query.updatedFrom()).isNotNull();
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        })
                .when(client)
                .getReceipts(any(), any());
        doAnswer(
                        invocation -> {
                            DhbClient.PaymentQuery query = invocation.getArgument(1);
                            assertThat(query.createdWindow()).isNotNull();
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        })
                .when(client)
                .getPayments(any(), any());
        seedOrderProjectionMappings(tenant, connector.id());
        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore,
                        client,
                        new FakeOrderProjectionClient(),
                        new FakeHrDhbStaffSyncClient());

        var result = worker.runOrderPull(caller, task.id(), null);

        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.windowFrom()).isNotNull();
        assertThat(result.windowTo()).isNotNull();
        assertThat(result.windowFrom()).isBefore(result.windowTo());
        assertThat(result.acceptedCount()).isEqualTo(1);
        assertThat(checkpoint(tenant, task.id()).cursorValue)
                .isEqualTo(result.windowTo().toString());
    }

    @Test
    void keepsRawLandingAndLookupIsolatedByConnectorForTheSamePayload() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView firstConnector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_RAW_FIRST",
                                "订货宝一",
                                "https://first.dhb.example",
                                "env://DHB_RAW_FIRST",
                                "ACTIVE",
                                0));
        ConnectorView secondConnector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_RAW_SECOND",
                                "订货宝二",
                                "https://second.dhb.example",
                                "env://DHB_RAW_SECOND",
                                "ACTIVE",
                                0));
        var firstTask = orderTaskFor(tenant, firstConnector.id());
        var secondTask = orderTaskFor(tenant, secondConnector.id());
        Instant from = Instant.parse("2026-08-04T00:00:00Z");
        Instant to = Instant.parse("2026-08-04T01:00:00Z");
        DhbClient.OrderSummary source = order("DHB-SAME", "12.50");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(
                                    query.page(),
                                    1,
                                    query.page().begin() == 0 ? List.of(source) : List.of());
                        });
        when(client.getOrderContent(any(), any()))
                .thenAnswer(invocation -> orderDetail(invocation.getArgument(1)));
        stubEmptyDependentOrderFeeds(client);
        seedOrderProjectionMappings(tenant, firstConnector.id());
        seedOrderProjectionMappings(tenant, secondConnector.id());
        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore,
                        client,
                        new FakeOrderProjectionClient(),
                        new FakeHrDhbStaffSyncClient());

        var first = worker.runOrderPull(caller, firstTask.id(), new SyncRunCommand(from, to, 1));
        var second = worker.runOrderPull(caller, secondTask.id(), new SyncRunCommand(from, to, 1));

        assertThat(first.acceptedCount()).isEqualTo(1);
        assertThat(second.acceptedCount()).isEqualTo(1);
        assertThat(rawLandingCount(tenant, "DHB-SAME")).isEqualTo(4L);
        assertThat(rawLandingConnectors(tenant, "DHB-SAME")).hasSize(2);
        assertThat(orderMirrorCount(tenant, "DHB-SAME")).isEqualTo(2L);
        assertThat(orderMirrorConnectors(tenant, "DHB-SAME")).hasSize(2);
        assertThat(outboxEventCount(tenant, "DHB_ORDER_MIRROR_UPSERTED")).isEqualTo(2L);
    }

    @Test
    void cachedOrderFactsUseExactScopedEvidenceAndDoNotTreatGrossMirrorAmountAsSettlement()
            throws Exception {
        UUID tenant = UUID.randomUUID(), otherTenant = UUID.randomUUID(), actor = UUID.randomUUID();
        var connector = store.createConnector(tenant, actor,
                new ConnectorCommand("DHB_CACHED", "缓存订单", "https://erp.dhb168.example/",
                        "env://RIGOUR_DHB_TEST", "ACTIVE", 0));
        var otherConnector = store.createConnector(tenant, actor,
                new ConnectorCommand("DHB_OTHER", "另一个接入", "https://erp.dhb168.example/",
                        "env://RIGOUR_DHB_TEST", "ACTIVE", 0));
        var task = orderTaskFor(tenant, connector.id());
        var runId = syncStore.beginRun(tenant, actor, task.id(), null, null).runId();
        String first = "DH.20261119.0715", second = "DH.20261119.0716";
        Instant mirrorTime = Instant.parse("2026-11-20T16:10:00Z");
        syncStore.persistOrderPage(tenant, task.id(), runId, List.of(
                new DhbClient.OrderSummary(second, second, "pending", new BigDecimal("234.00"),
                        mirrorTime, mirrorTime, "CLIENT-2", "UNPAID", Map.of("OrderSN", second))),
                mirrorTime);
        syncStore.persistRawObject(tenant, connector.id(), runId, "ORDER_DETAIL", first, "1",
                mirrorTime, Map.of("detail", Map.of("ClientName", "订单客户", "SalesmanID", "STAFF-1",
                        "SalesmanName", "来源业务员", "OrderDate", "2026-11-19 23:30:00",
                        "DiscountTotal", "196.36", "OrderTotal", "234.00")), mirrorTime);
        syncStore.persistRawObject(tenant, connector.id(), runId, "ORDER_DETAIL", second, "1",
                mirrorTime, Map.of("ClientName", "镜像日期客户", "SalesmanID", "STAFF-2",
                        "SalesmanName", "未匹配业务员", "OrderTotal", "234.00"), mirrorTime);
        syncStore.persistRawObject(tenant, otherConnector.id(), null, "ORDER_DETAIL", first, "1",
                mirrorTime, Map.of("ClientName", "另一个接入客户", "DiscountTotal", "1.00"), mirrorTime);
        syncStore.upsertExternalObjectMapping(tenant, actor,
                new DhbSyncStore.ExternalObjectMappingWrite(connector.id(), "STAFF", "STAFF-1", null,
                        "HR", "EMPLOYEE", 42L, "EMP-42", "ACTIVE", runId, mirrorTime,
                        null, null, null));
        syncStore.upsertExternalObjectMapping(tenant, actor,
                new DhbSyncStore.ExternalObjectMappingWrite(otherConnector.id(), "STAFF", "STAFF-2", null,
                        "HR", "EMPLOYEE", 43L, "EMP-OTHER", "ACTIVE", null, mirrorTime,
                        null, null, null));

        String permission = "integration:dhb:cached-order-facts:read";
        var setCaller = AuthorizationContext.class.getDeclaredMethod("set", CallerIdentity.class);
        var clearCaller = AuthorizationContext.class.getDeclaredMethod("clear");
        setCaller.setAccessible(true);
        clearCaller.setAccessible(true);
        try {
            setCaller.invoke(null, new CallerIdentity("SERVICE", actor, tenant, null, null,
                    UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(permission)));
            assertThat(integrationService.cachedOrderFacts(connector.id(),
                    List.of(first, second, first, first.toLowerCase(java.util.Locale.ROOT))))
                    .containsExactly(
                            new CachedOrderFacts(first, "订单客户", "EMP-42", "来源业务员",
                                    LocalDate.of(2026, 11, 19), new BigDecimal("196.36")),
                            new CachedOrderFacts(second, "镜像日期客户", null, "未匹配业务员",
                                    LocalDate.of(2026, 11, 21), null));
            setCaller.invoke(null, new CallerIdentity("SERVICE", actor, otherTenant, null, null,
                    UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(permission)));
            assertThatThrownBy(() -> integrationService.cachedOrderFacts(connector.id(), List.of(first)))
                    .isInstanceOf(AuthorizationDeniedException.class);
            setCaller.invoke(null, new CallerIdentity("TENANT", actor, tenant, actor, null,
                    UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(permission)));
            assertThatThrownBy(() -> integrationService.cachedOrderFacts(connector.id(), List.of(first)))
                    .isInstanceOf(AuthorizationDeniedException.class);
            setCaller.invoke(null, new CallerIdentity("SERVICE", actor, tenant, null, null,
                    UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("integration:dhb:read")));
            assertThatThrownBy(() -> integrationService.cachedOrderFacts(connector.id(), List.of(first)))
                    .isInstanceOf(AuthorizationDeniedException.class);
        } finally {
            clearCaller.invoke(null);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void projectsRepeatedSkuAccordingToSourceLineIdentity(boolean sameSourceLine) {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView connector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_DUPLICATE_LINE",
                                "订货宝重复明细",
                                "https://duplicate-line.dhb.example",
                                "env://DHB_DUPLICATE_LINE",
                                "ACTIVE",
                                0));
        var task = orderTaskFor(tenant, connector.id());
        Instant from = Instant.parse("2026-08-04T00:00:00Z");
        Instant to = Instant.parse("2026-08-04T01:00:00Z");
        DhbClient.OrderSummary source = order("DHB-DUP-LINE", "56.00");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(
                                    query.page(),
                                    1,
                                    query.page().begin() == 0 ? List.of(source) : List.of());
                        });
        Map<String, Object> firstLine =
                new java.util.LinkedHashMap<>(
                        orderProductRow("PROD-1", "SKU-1", "2", "10.00", "箱"));
        Map<String, Object> secondLine =
                new java.util.LinkedHashMap<>(
                        orderProductRow("PROD-1", "SKU-1", "3", "12.00", "箱"));
        if (sameSourceLine) {
            firstLine.put("orders_list_id", "SOURCE-LINE-1");
            secondLine.put("orders_list_id", "SOURCE-LINE-1");
        }
        when(client.getOrderContent(any(), any()))
                .thenReturn(orderDetail("DHB-DUP-LINE", List.of(firstLine, secondLine)));
        stubEmptyDependentOrderFeeds(client);
        seedOrderProjectionMappings(tenant, connector.id());
        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        FakeOrderProjectionClient orderProjection = new FakeOrderProjectionClient();
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore, client, orderProjection, new FakeHrDhbStaffSyncClient());

        var result = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.acceptedCount()).isEqualTo(1);
        SalesOrderDetailView projected = orderProjection.rows.values().iterator().next();
        if (sameSourceLine) {
            assertThat(projected.lines()).hasSize(1);
            assertThat(projected.lines().getFirst().quantity()).isEqualByComparingTo("5");
            assertThat(projected.lines().getFirst().unitPrice()).isEqualByComparingTo("11.200000");
        } else {
            // 没有来源行 ID 时，相同 SKU 可以是两条不同价格的真实明细，不能擅自合并。
            assertThat(projected.lines()).hasSize(2);
            assertThat(projected.lines().get(0).quantity()).isEqualByComparingTo("2");
            assertThat(projected.lines().get(0).unitPrice()).isEqualByComparingTo("10.000000");
            assertThat(projected.lines().get(1).quantity()).isEqualByComparingTo("3");
            assertThat(projected.lines().get(1).unitPrice()).isEqualByComparingTo("12.000000");
        }
    }

    @Test
    void resolvesOrderProductSkuByMappedProductSourceIdWhenLineOnlyCarriesProductCode() {
        UUID tenant = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        ConnectorView connector =
                store.createConnector(
                        tenant,
                        actor,
                        new ConnectorCommand(
                                "DHB_PRODUCT_CODE_ONLY",
                                "订货宝商品编码明细",
                                "https://product-code.dhb.example",
                                "env://DHB_PRODUCT_CODE_ONLY",
                                "ACTIVE",
                                0));
        var task = orderTaskFor(tenant, connector.id());
        Instant from = Instant.parse("2026-08-04T00:00:00Z");
        Instant to = Instant.parse("2026-08-04T01:00:00Z");
        DhbClient.OrderSummary source = order("DHB-CODE-ONLY", "20.00");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.OrderQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(
                                    query.page(),
                                    1,
                                    query.page().begin() == 0 ? List.of(source) : List.of());
                        });
        when(client.getOrderContent(any(), any()))
                .thenReturn(
                        orderDetail(
                                "DHB-CODE-ONLY",
                                List.of(
                                        Map.of(
                                                "Coding", "P-1",
                                                "OptionsGoodsNo", "SKU-1",
                                                "Name", "酸麻粉面菜蛋",
                                                "multiName", "箱装",
                                                "ContentNumber", "2",
                                                "ContentPrice", "10.00",
                                                "Units", "箱"))));
        stubEmptyDependentOrderFeeds(client);
        seedMapping(
                tenant,
                connector.id(),
                "CUSTOMER",
                "CLIENT-1",
                "上海静安店",
                "CRM",
                "CUSTOMER",
                1L,
                "CUS-1");
        seedMapping(
                tenant,
                connector.id(),
                "PRODUCT_SPU",
                "PROD-1",
                "P-1",
                "ERP",
                "PRODUCT",
                10L,
                "SP202608220001");
        seedMapping(
                tenant,
                connector.id(),
                "PRODUCT_SKU",
                "PROD-1::SKU-1",
                "SKU-1",
                "ERP",
                "PRODUCT_VARIANT",
                11L,
                "SK202608220001");
        CallerIdentity caller =
                new CallerIdentity(
                        "TENANT",
                        actor,
                        tenant,
                        actor,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        Set.of(),
                        Set.of("integration:dhb:write"));
        FakeOrderProjectionClient orderProjection = new FakeOrderProjectionClient();
        DhbOrderSyncService worker =
                new DhbOrderSyncService(
                        syncStore, client, orderProjection, new FakeHrDhbStaffSyncClient());

        var result = worker.runOrderPull(caller, task.id(), new SyncRunCommand(from, to, 1));

        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(result.acceptedCount()).isEqualTo(1);
        SalesOrderDetailView projected = orderProjection.rows.values().iterator().next();
        assertThat(projected.lines().getFirst().productCodeSnapshot()).isEqualTo("SP202608220001");
        assertThat(projected.lines().getFirst().skuCodeSnapshot()).isEqualTo("SK202608220001");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "2026-08-21T07:52:25Z, NEW, true, true, 1, 2026-08-30T16:00:00Z",
        "2026-09-03T15:59:59Z, NEW, true, true, 1, 2026-08-30T16:00:00Z",
        "2026-09-03T16:00:00Z, NEW, true, true, 1, 2026-09-03T16:00:00Z",
        "2026-08-21T07:52:25Z, BOUND, true, true, 0,",
        "2026-08-21T07:52:25Z, HISTORY_PENDING, true, true, 0,",
        "2026-08-21T07:52:25Z, NEW, false, true, 0,",
        "2026-08-21T07:52:25Z, NEW, true, false, 0,"
    })
    void replaysOrderWithSavedListEvidenceAndPreservesHistoryProtection(
            Instant sourceDate, String intakeState, boolean savedList, boolean mapped,
            int expectedCreated, Instant expectedDate) {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID();
        var connector = store.createConnector(tenant, actor,
                new ConnectorCommand("DHB_REPLAY", "历史重放", "https://erp.dhb168.example/",
                        "env://RIGOUR_DHB_TEST", "ACTIVE", 0));
        var task = orderTaskFor(tenant, connector.id());
        String sourceNo = "DH.20260821.REPLAY";
        if (savedList) {
            var seedRun = syncStore.beginRun(tenant, actor, task.id(), null, null);
            syncStore.persistOrderPage(tenant, task.id(), seedRun.runId(), List.of(
                    new DhbClient.OrderSummary(sourceNo, sourceNo, "pending", new BigDecimal("12.50"),
                            sourceDate, sourceDate.plusSeconds(60), "CLIENT-1", "UNPAID",
                            Map.of("OrderSN", sourceNo, "ClientNO", "CLIENT-1"))), Instant.now());
            syncStore.finishRun(tenant, actor, task.id(), seedRun.runId(), null, null,
                    "SUCCEEDED", 1, 1, 0, 0, null, null, null);
            assertThat(syncStore.findOrderSummary(tenant, connector.id(), sourceNo).createdAt())
                    .isEqualTo(sourceDate);
            assertThat(syncStore.findOrderSummary(UUID.randomUUID(), connector.id(), sourceNo)).isNull();
            assertThat(syncStore.findOrderSummary(tenant, UUID.randomUUID(), sourceNo)).isNull();
        }
        if (mapped) seedOrderProjectionMappings(tenant, connector.id());
        var attributes = new LinkedHashMap<>(orderDetail(sourceNo).attributes());
        attributes.remove("OrderDate");
        DhbClient client = mock(DhbClient.class);
        when(client.getOrderContent(any(), any())).thenReturn(
                new DhbClient.OrderDetail(sourceNo, "pending", new BigDecimal("12.50"), attributes));
        var projection = org.mockito.Mockito.spy(new FakeOrderProjectionClient());
        org.mockito.Mockito.doReturn(new com.rigour.order.api.v1.model.HistorySyncModels.Intake(
                        intakeState, "BOUND".equals(intakeState) ? UUID.randomUUID().toString() : null, null))
                .when(projection).registerSourceOrder(any(), any());
        var caller = new CallerIdentity("TENANT", actor, tenant, actor, null, UUID.randomUUID(),
                0, 0, 0, Set.of(), Set.of("integration:dhb:write"));
        var replayStore = org.mockito.Mockito.spy(syncStore);
        var worker = new DhbOrderSyncService(replayStore, client, projection, new FakeHrDhbStaffSyncClient());
        var command = new SyncRunCommand(null, null, null, "SALES_ORDER", sourceNo);

        var result = worker.runOrderPull(caller, task.id(), command);

        assertThat(result.createdCount()).isEqualTo(expectedCreated);
        assertThat(result.rejectedCount()).isEqualTo(savedList && mapped ? 0 : 1);
        org.mockito.Mockito.verify(replayStore, org.mockito.Mockito.never()).resolveRecoveredProjectionIssues(any(), any());
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).getOrders(any(), any());
        if (expectedCreated == 1) {
            var created = org.mockito.ArgumentCaptor.forClass(SalesOrderCommand.class);
            org.mockito.Mockito.verify(projection).createSalesOrder(any(), created.capture());
            assertThat(created.getValue().orderDate()).isEqualTo(expectedDate);
            assertThat(created.getValue().sourceCreatedAt()).isEqualTo(sourceDate);
            assertThat(created.getValue().customerId()).isEqualTo(1L);
            assertThat(created.getValue().lines().getFirst().productId()).isEqualTo(10L);
            assertThat(created.getValue().lines().getFirst().productVariantId()).isEqualTo(11L);
            assertThat(worker.runOrderPull(caller, task.id(), command).createdCount()).isZero();
            assertThat(projection.created).isEqualTo(1);
            org.mockito.Mockito.verify(replayStore, org.mockito.Mockito.atLeastOnce())
                    .resolveProjectionIssues(org.mockito.ArgumentMatchers.eq(tenant), any(),
                            org.mockito.ArgumentMatchers.eq("SALES_ORDER"), org.mockito.ArgumentMatchers.eq(sourceNo));
        } else {
            org.mockito.Mockito.verify(projection, org.mockito.Mockito.never()).createSalesOrder(any(), any());
            org.mockito.Mockito.verify(projection, org.mockito.Mockito.never()).updateSalesOrder(any(), any(), any());
        }
        assertThat(checkpoint(tenant, task.id())).isNull();
    }

    private static DhbClient.OrderSummary order(String orderNumber, String amount) {
        Instant updatedAt = Instant.parse("2026-08-04T00:30:00Z");
        return new DhbClient.OrderSummary(
                orderNumber,
                orderNumber,
                "pending",
                new BigDecimal(amount),
                updatedAt.minusSeconds(60),
                updatedAt,
                "CLIENT-1",
                "UNPAID",
                Map.of("OrderSN", orderNumber, "OrderTotal", amount, "OrderStatus", "pending"));
    }

    private static void stubEmptyDependentOrderFeeds(DhbClient client) {
        when(client.getTransferOrders(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.TransferOrderQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        });
        when(client.getShipments(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.ShipmentQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        });
        when(client.getReceipts(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.ReceiptQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        });
        when(client.getPayments(any(), any()))
                .thenAnswer(
                        invocation -> {
                            DhbClient.PaymentQuery query = invocation.getArgument(1);
                            return new DhbClient.Page<>(query.page(), 0, List.of());
                        });
    }

    private static DhbClient.OrderDetail orderDetail(String orderNumber) {
        return orderDetail(
                orderNumber, List.of(orderProductRow("PROD-1", "SKU-1", "2", "10.00", "箱")));
    }

    private static DhbClient.OrderDetail orderDetailWithArea(String orderNumber, String areaId) {
        Map<String, Object> attributes = new LinkedHashMap<>(orderDetail(orderNumber).attributes());
        attributes.put("ClientAreaID", areaId);
        attributes.put("ClientAreaName", "武汉");
        return new DhbClient.OrderDetail(
                orderNumber, "pending", new BigDecimal("12.50"), attributes);
    }

    private static DhbClient.OrderDetail orderDetail(
            String orderNumber, List<Map<String, Object>> products) {
        return new DhbClient.OrderDetail(
                orderNumber,
                "pending",
                new BigDecimal("12.50"),
                Map.of(
                        "OrderSN", orderNumber,
                        "OrderStatus", "pending",
                        "OrderDate", "2026-08-04 08:30:00",
                        "ClientNO", "CLIENT-1",
                        "ClientName", "上海静安店",
                        "SalesmanName", "刘彦",
                        "OrderReceiveName", "张三",
                        "OrderReceivePhone", "13800000000",
                        "OrderProduct", products));
    }

    private static Map<String, Object> orderProductRow(
            String productSourceId,
            String skuSourceId,
            String quantity,
            String unitPrice,
            String unit) {
        return Map.of(
                "Guid", productSourceId,
                "OptionsGoodsNo", skuSourceId,
                "Name", "酸麻粉面菜蛋",
                "Coding", "P-1",
                "multiName", "箱装",
                "ContentNumber", quantity,
                "ContentPrice", unitPrice,
                "Units", unit);
    }

    private void seedOrderProjectionMappings(UUID tenantId, UUID connectorId) {
        seedMapping(
                tenantId,
                connectorId,
                "CUSTOMER",
                "CLIENT-1",
                "上海静安店",
                "CRM",
                "CUSTOMER",
                1L,
                "CUS-1");
        seedMapping(
                tenantId,
                connectorId,
                "PRODUCT_SPU",
                "PROD-1",
                "酸麻粉面菜蛋",
                "ERP",
                "PRODUCT",
                10L,
                "P-1");
        seedMapping(
                tenantId,
                connectorId,
                "PRODUCT_SKU",
                "PROD-1::SKU-1",
                "箱装",
                "ERP",
                "PRODUCT_VARIANT",
                11L,
                "SKU-1");
    }

    private void seedMapping(
            UUID tenantId,
            UUID connectorId,
            String sourceObjectType,
            String sourceObjectId,
            String sourceObjectNo,
            String internalDomain,
            String internalObjectType,
            Long internalObjectId,
            String internalObjectNo) {
        ExternalObjectMappingEntity row = new ExternalObjectMappingEntity();
        row.id = IntegrationUuidCodec.encode(UUID.randomUUID());
        row.tenantId = IntegrationUuidCodec.encode(tenantId);
        row.connectorId = IntegrationUuidCodec.encode(connectorId);
        row.sourceSystem = "DHB";
        row.sourceObjectType = sourceObjectType;
        row.sourceObjectId = sourceObjectId;
        row.sourceObjectNo = sourceObjectNo;
        row.internalDomain = internalDomain;
        row.internalObjectType = internalObjectType;
        row.internalObjectId = internalObjectId;
        row.internalObjectNo = internalObjectNo;
        row.mappingStatus = "ACTIVE";
        row.lastSeenAt = LocalDateTime.now(ZoneOffset.UTC);
        row.version = 0L;
        row.createdAt = row.lastSeenAt;
        row.updatedAt = row.lastSeenAt;
        externalObjectMappingMapper.insert(row);
    }

    private static final class FakeOrderProjectionClient
            implements OrderSalesOrderProjectionClient {
        @Override
        public java.util.List<String> pendingReversals(com.rigour.shared.context.CallerIdentity caller, java.util.UUID connectorId) {
            return java.util.List.of();
        }
        @Override
        public com.rigour.order.api.v1.model.HistorySyncModels.Intake recheckSalesReturns(
                CallerIdentity caller, UUID connectorId) {
            return new com.rigour.order.api.v1.model.HistorySyncModels.Intake("UNCHANGED", null, null);
        }
        @Override
        public com.rigour.order.api.v1.model.HistorySyncModels.Intake saveSalesReturn(
                CallerIdentity caller, com.rigour.order.api.v1.model.HistorySyncModels.SalesReturn document) {
            return new com.rigour.order.api.v1.model.HistorySyncModels.Intake("APPLIED", null, null);
        }
        @Override
        public com.rigour.order.api.v1.model.HistorySyncModels.Intake reconcileReversals(
                com.rigour.shared.context.CallerIdentity caller, com.rigour.order.api.v1.model.HistorySyncModels.ReversalEvidence evidence) {
            throw new UnsupportedOperationException();
        }

        @Override public com.rigour.order.api.v1.model.HistorySyncModels.Intake registerSourceOrder(CallerIdentity caller,com.rigour.order.api.v1.model.HistorySyncModels.SourceOrder c){return new com.rigour.order.api.v1.model.HistorySyncModels.Intake("NEW",null,null);}
        @Override public com.rigour.order.api.v1.model.HistorySyncModels.Intake registerReceipt(CallerIdentity caller,com.rigour.order.api.v1.model.HistorySyncModels.Receipt c){return new com.rigour.order.api.v1.model.HistorySyncModels.Intake("NEW",null,null);}

        private final Map<Long, SalesOrderDetailView> rows = new java.util.LinkedHashMap<>();
        private final Map<Long, SalesPaymentRecordDetailView> payments =
                new java.util.LinkedHashMap<>();
        private final Map<Long, FundDocumentDetailView> fundDocuments =
                new java.util.LinkedHashMap<>();
        private final Map<Long, SalesRefundRecordDetailView> refunds =
                new java.util.LinkedHashMap<>();
        private final Map<Long, SalesShipmentDetailView> shipments =
                new java.util.LinkedHashMap<>();
        private long nextId = 100;
        private long nextPaymentId = 1000;
        private long nextFundDocumentId = 1200;
        private long nextRefundId = 1500;
        private long nextShipmentId = 2000;
        private int created;
        private int paymentCreated;
        private int fundDocumentCreated;
        private int refundCreated;
        private int shipmentCreated;

        @Override
        public SalesOrderDetailView salesOrder(CallerIdentity caller, Long id) {
            return Optional.ofNullable(rows.get(id))
                    .orElseThrow(() -> new IllegalArgumentException("sales order not found"));
        }

        @Override
        public Optional<SalesOrderDetailView> findSalesOrderBySource(
                CallerIdentity caller, String sourceSystemCode, String sourceOrderNo) {
            if (sourceSystemCode == null
                    || sourceSystemCode.isBlank()
                    || sourceOrderNo == null
                    || sourceOrderNo.isBlank()) {
                return Optional.empty();
            }
            String normalizedSourceOrderNo = sourceOrderNo.strip();
            return rows.values().stream()
                    .filter(row -> sourceSystemCode.equalsIgnoreCase(row.sourceSystemCode()))
                    .filter(row -> normalizedSourceOrderNo.equals(row.sourceOrderNo()))
                    .findFirst();
        }

        @Override
        public SalesOrderDetailView createSalesOrder(
                CallerIdentity caller, SalesOrderCommand command) {
            created++;
            SalesOrderDetailView value =
                    detail(nextId++, "DD2026080400" + created, command, "DRAFT", 1);
            rows.put(value.id(), value);
            return value;
        }

        @Override
        public SalesOrderDetailView updateSalesOrder(
                CallerIdentity caller, Long id, SalesOrderCommand command) {
            SalesOrderDetailView value =
                    detail(
                            id,
                            rows.get(id).orderNo(),
                            command,
                            Boolean.TRUE.equals(command.submit()) ? "SUBMITTED" : "DRAFT",
                            command.revision() + 1);
            rows.put(id, value);
            return value;
        }

        @Override
        public SalesOrderDetailView updateSalesOrderSourceStatus(
                CallerIdentity caller, Long id, SalesOrderSourceStatusCommand command) {
            SalesOrderDetailView current = salesOrder(caller, id);
            SalesOrderCommand updated =
                    new SalesOrderCommand(
                            current.customerId(),
                            current.sourceSystemCode(),
                            current.sourceOrderNo(),
                            command.sourceStatusCode(),
                            current.sourceCreatorId(),
                            current.sourceCreatorStaffCode(),
                            current.sourceCreatorName(),
                            current.customerCodeSnapshot(),
                            current.customerNameSnapshot(),
                            current.contactNameSnapshot(),
                            current.contactPhoneSnapshot(),
                            current.regionCode(),
                            current.ownerSalesUserId(),
                            current.ownerSalesName(),
                            current.ownerEmployeeCode(),
                            current.ownerEmployeeNameSnapshot(),
                            current.orderDate(),
                            current.orderTypeCode(),
                            current.paymentMethodCode(),
                            current.discountRate(),
                            current.discountAmount(),
                            current.remark(),
                            current.lines().stream()
                                    .map(
                                            line ->
                                                    new SalesOrderLineCommand(
                                                            line.productId(),
                                                            line.productVariantId(),
                                                            line.productCodeSnapshot(),
                                                            line.skuCodeSnapshot(),
                                                            line.productNameSnapshot(),
                                                            line.specificationSnapshot(),
                                                            line.unitCode(),
                                                            line.quantity(),
                                                            line.unitPrice(),
                                                            line.discountRate(),
                                                            line.discountAmount(),
                                                            line.remark()))
                                    .toList(),
                            "SUBMITTED".equals(current.orderStatusCode()),
                            command.revision());
            SalesOrderDetailView value =
                    detail(
                            id,
                            current.orderNo(),
                            updated,
                            current.orderStatusCode(),
                            command.revision() + 1);
            rows.put(id, value);
            return value;
        }

        @Override
        public SalesOrderDetailView updateSalesOrderSourceProjection(
                CallerIdentity caller, Long id, SalesOrderSourceProjectionCommand command) {
            SalesOrderDetailView current = salesOrder(caller, id);
            SalesOrderCommand updated =
                    new SalesOrderCommand(
                            current.customerId(),
                            current.sourceSystemCode(),
                            current.sourceOrderNo(),
                            first(command.sourceStatusCode(), current.sourceStatusCode()),
                            first(command.sourceCreatorId(), current.sourceCreatorId()),
                            first(
                                    command.sourceCreatorStaffCode(),
                                    current.sourceCreatorStaffCode()),
                            first(command.sourceCreatorName(), current.sourceCreatorName()),
                            current.customerCodeSnapshot(),
                            current.customerNameSnapshot(),
                            current.contactNameSnapshot(),
                            current.contactPhoneSnapshot(),
                            first(current.regionCode(), command.regionCode()),
                            first(command.ownerSalesUserId(), current.ownerSalesUserId()),
                            first(command.ownerSalesName(), current.ownerSalesName()),
                            first(command.ownerEmployeeCode(), current.ownerEmployeeCode()),
                            first(
                                    command.ownerEmployeeNameSnapshot(),
                                    current.ownerEmployeeNameSnapshot()),
                            current.orderDate(),
                            current.orderTypeCode(),
                            current.paymentMethodCode(),
                            current.discountRate(),
                            current.discountAmount(),
                            current.remark(),
                            current.lines().stream()
                                    .map(
                                            line ->
                                                    new SalesOrderLineCommand(
                                                            line.productId(),
                                                            line.productVariantId(),
                                                            line.productCodeSnapshot(),
                                                            line.skuCodeSnapshot(),
                                                            line.productNameSnapshot(),
                                                            line.specificationSnapshot(),
                                                            line.unitCode(),
                                                            line.quantity(),
                                                            line.unitPrice(),
                                                            line.discountRate(),
                                                            line.discountAmount(),
                                                            line.remark()))
                                    .toList(),
                            "SUBMITTED".equals(current.orderStatusCode()),
                            command.revision());
            SalesOrderDetailView value =
                    detail(
                            id,
                            current.orderNo(),
                            updated,
                            current.orderStatusCode(),
                            command.revision() + 1);
            rows.put(id, value);
            return value;
        }

        /** 模拟历史来源单：已提交但当时没有地区归属。 */
        void blankRegionAndSubmit(long id) {
            SalesOrderDetailView current = rows.get(id);
            SalesOrderCommand base = command(current);
            SalesOrderCommand blanked =
                    new SalesOrderCommand(
                            base.customerId(),
                            base.sourceSystemCode(),
                            base.sourceOrderNo(),
                            base.sourceStatusCode(),
                            base.sourceCreatorId(),
                            base.sourceCreatorStaffCode(),
                            base.sourceCreatorName(),
                            base.customerCodeSnapshot(),
                            base.customerNameSnapshot(),
                            base.contactNameSnapshot(),
                            base.contactPhoneSnapshot(),
                            null,
                            base.ownerSalesUserId(),
                            base.ownerSalesName(),
                            base.ownerEmployeeCode(),
                            base.ownerEmployeeNameSnapshot(),
                            base.orderDate(),
                            base.orderTypeCode(),
                            base.paymentMethodCode(),
                            base.discountRate(),
                            base.discountAmount(),
                            base.remark(),
                            base.lines(),
                            true,
                            base.revision());
            rows.put(id, detail(id, current.orderNo(), blanked, "SUBMITTED", current.revision() + 1));
        }

        private static String first(String preferred, String fallback) {
            return preferred == null || preferred.isBlank() ? fallback : preferred;
        }

        @Override
        public SalesOrderDetailView cancelSalesOrder(CallerIdentity caller, Long id, int revision) {
            SalesOrderDetailView current = salesOrder(caller, id);
            SalesOrderDetailView cancelled =
                    detail(id, current.orderNo(), command(current), "CANCELLED", revision + 1);
            rows.put(id, cancelled);
            return cancelled;
        }

        @Override
        public SalesOrderDetailView cancelSalesOrderBySource(
                CallerIdentity caller, Long id, int revision) {
            return cancelSalesOrder(caller, id, revision);
        }

        @Override
        public SalesPaymentRecordDetailView salesPayment(CallerIdentity caller, Long id) {
            return Optional.ofNullable(payments.get(id))
                    .orElseThrow(() -> new IllegalArgumentException("sales payment not found"));
        }

        @Override
        public Optional<SalesPaymentRecordDetailView> findSalesPaymentBySource(
                CallerIdentity caller, String sourceSystemCode, String sourceDocumentNo) {
            if (sourceSystemCode == null
                    || sourceSystemCode.isBlank()
                    || sourceDocumentNo == null
                    || sourceDocumentNo.isBlank()) {
                return Optional.empty();
            }
            String normalizedSourceDocumentNo = sourceDocumentNo.strip();
            return payments.values().stream()
                    .filter(row -> sourceSystemCode.equalsIgnoreCase(row.sourceSystemCode()))
                    .filter(row -> normalizedSourceDocumentNo.equals(row.sourceDocumentNo()))
                    .findFirst();
        }

        @Override
        public SalesPaymentRecordDetailView createSalesPayment(
                CallerIdentity caller, SalesPaymentRecordCommand command) {
            paymentCreated++;
            SalesPaymentRecordDetailView value =
                    payment(nextPaymentId++, "PAY2026080400" + paymentCreated, command, 1);
            payments.put(value.id(), value);
            return value;
        }

        @Override
        public SalesPaymentRecordDetailView updateSalesPayment(
                CallerIdentity caller, Long id, SalesPaymentRecordCommand command) {
            SalesPaymentRecordDetailView value =
                    payment(id, payments.get(id).paymentNo(), command, command.revision() + 1);
            payments.put(id, value);
            return value;
        }

        @Override
        public FundDocumentDetailView fundDocument(CallerIdentity caller, Long id) {
            return Optional.ofNullable(fundDocuments.get(id))
                    .orElseThrow(() -> new IllegalArgumentException("fund document not found"));
        }

        @Override
        public FundDocumentDetailView createFundDocument(
                CallerIdentity caller, FundDocumentCommand command) {
            fundDocumentCreated++;
            FundDocumentDetailView value =
                    fundDocument(
                            nextFundDocumentId++, "FD2026080400" + fundDocumentCreated, command, 1);
            fundDocuments.put(value.id(), value);
            return value;
        }

        @Override
        public FundDocumentDetailView updateFundDocument(
                CallerIdentity caller, Long id, FundDocumentCommand command) {
            FundDocumentDetailView value =
                    fundDocument(
                            id,
                            fundDocuments.get(id).documentNo(),
                            command,
                            command.revision() + 1);
            fundDocuments.put(id, value);
            return value;
        }

        @Override
        public SalesRefundRecordDetailView salesRefund(CallerIdentity caller, Long id) {
            return Optional.ofNullable(refunds.get(id))
                    .orElseThrow(() -> new IllegalArgumentException("sales refund not found"));
        }

        @Override
        public SalesRefundRecordDetailView createSalesRefund(
                CallerIdentity caller, SalesRefundRecordCommand command) {
            refundCreated++;
            SalesRefundRecordDetailView value =
                    refund(nextRefundId++, "TK2026080400" + refundCreated, command, 1);
            refunds.put(value.id(), value);
            return value;
        }

        @Override
        public SalesRefundRecordDetailView updateSalesRefund(
                CallerIdentity caller, Long id, SalesRefundRecordCommand command) {
            SalesRefundRecordDetailView value =
                    refund(id, refunds.get(id).refundNo(), command, command.revision() + 1);
            refunds.put(id, value);
            return value;
        }

        @Override
        public SalesShipmentDetailView salesShipment(CallerIdentity caller, Long id) {
            return Optional.ofNullable(shipments.get(id))
                    .orElseThrow(() -> new IllegalArgumentException("sales shipment not found"));
        }

        @Override
        public SalesShipmentDetailView createSalesShipment(
                CallerIdentity caller, SalesShipmentCommand command) {
            shipmentCreated++;
            SalesShipmentDetailView value =
                    shipment(nextShipmentId++, "FH2026080400" + shipmentCreated, command, 1);
            shipments.put(value.id(), value);
            return value;
        }

        @Override
        public SalesShipmentDetailView updateSalesShipment(
                CallerIdentity caller, Long id, SalesShipmentCommand command) {
            SalesShipmentDetailView value =
                    shipment(id, shipments.get(id).shipmentNo(), command, command.revision() + 1);
            shipments.put(id, value);
            return value;
        }

        private static SalesOrderDetailView detail(
                Long id, String orderNo, SalesOrderCommand command, String status, int revision) {
            BigDecimal totalQuantity =
                    command.lines().stream()
                            .map(SalesOrderLineCommand::quantity)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal payableAmount =
                    command.lines().stream()
                            .map(line -> line.quantity().multiply(line.unitPrice()))
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
            List<SalesOrderLineView> lines =
                    command.lines().stream()
                            .map(
                                    line ->
                                            new SalesOrderLineView(
                                                    1L,
                                                    1,
                                                    line.productId(),
                                                    line.productVariantId(),
                                                    line.productCodeSnapshot(),
                                                    line.skuCodeSnapshot(),
                                                    line.productNameSnapshot(),
                                                    line.specificationSnapshot(),
                                                    line.unitCode(),
                                                    line.quantity(),
                                                    line.unitPrice(),
                                                    line.discountRate(),
                                                    line.discountAmount(),
                                                    line.quantity().multiply(line.unitPrice()),
                                                    line.remark()))
                            .toList();
            return new SalesOrderDetailView(
                    id,
                    orderNo,
                    command.sourceSystemCode(),
                    command.sourceOrderNo(),
                    command.sourceStatusCode(),
                    command.sourceCreatorId(),
                    command.sourceCreatorStaffCode(),
                    command.sourceCreatorName(),
                    command.customerId(),
                    command.customerCodeSnapshot(),
                    command.customerNameSnapshot(),
                    command.contactNameSnapshot(),
                    command.contactPhoneSnapshot(),
                    command.regionCode(),
                    command.ownerSalesUserId(),
                    command.ownerSalesName(),
                    command.ownerEmployeeCode(),
                    command.ownerEmployeeNameSnapshot(),
                    command.orderDate(),
                    null,
                    null,
                    null,
                    status,
                    command.orderTypeCode(),
                    command.paymentMethodCode(),
                    "UNPAID",
                    "PENDING",
                    totalQuantity,
                    payableAmount,
                    command.discountRate(),
                    command.discountAmount(),
                    payableAmount,
                    BigDecimal.ZERO,
                    payableAmount,
                    command.remark(),
                    revision,
                    "TEST",
                    Instant.now(),
                    "TEST",
                    Instant.now(),
                    lines);
        }

        private static SalesOrderCommand command(SalesOrderDetailView source) {
            return new SalesOrderCommand(
                    source.customerId(),
                    source.sourceSystemCode(),
                    source.sourceOrderNo(),
                    source.sourceStatusCode(),
                    source.sourceCreatorId(),
                    source.sourceCreatorStaffCode(),
                    source.sourceCreatorName(),
                    source.customerCodeSnapshot(),
                    source.customerNameSnapshot(),
                    source.contactNameSnapshot(),
                    source.contactPhoneSnapshot(),
                    source.regionCode(),
                    source.ownerSalesUserId(),
                    source.ownerSalesName(),
                    source.ownerEmployeeCode(),
                    source.ownerEmployeeNameSnapshot(),
                    source.orderDate(),
                    source.orderTypeCode(),
                    source.paymentMethodCode(),
                    source.discountRate(),
                    source.discountAmount(),
                    source.remark(),
                    source.lines().stream()
                            .map(
                                    line ->
                                            new SalesOrderLineCommand(
                                                    line.productId(),
                                                    line.productVariantId(),
                                                    line.productCodeSnapshot(),
                                                    line.skuCodeSnapshot(),
                                                    line.productNameSnapshot(),
                                                    line.specificationSnapshot(),
                                                    line.unitCode(),
                                                    line.quantity(),
                                                    line.unitPrice(),
                                                    line.discountRate(),
                                                    line.discountAmount(),
                                                    line.remark()))
                            .toList(),
                    true,
                    source.revision());
        }

        private static SalesPaymentRecordDetailView payment(
                Long id, String paymentNo, SalesPaymentRecordCommand command, int revision) {
            return new SalesPaymentRecordDetailView(
                    id,
                    paymentNo,
                    command.connectorId(),
                    command.sourceSystemCode(),
                    command.sourceDocumentNo(),
                    command.orderId(),
                    "DD202608040001",
                    1L,
                    "KH202608040001",
                    "测试客户",
                    command.collectorStaffCode(),
                    command.collectorNameSnapshot(),
                    command.paymentTime(),
                    command.paymentMethodCode(),
                    command.paidAmount(),
                    command.voucherKeys(),
                    command.remark(),
                    revision,
                    "TEST",
                    Instant.now(),
                    "TEST",
                    Instant.now());
        }

        private static FundDocumentDetailView fundDocument(
                Long id, String documentNo, FundDocumentCommand command, int revision) {
            return new FundDocumentDetailView(
                    id,
                    documentNo,
                    command.connectorId(),
                    command.sourceSystemCode(),
                    command.directionCode(),
                    command.relatedOrderId(),
                    command.salesOrderNoSnapshot(),
                    command.customerId(),
                    command.customerCodeSnapshot(),
                    command.customerNameSnapshot(),
                    command.counterpartyTypeCode(),
                    command.counterpartyCodeSnapshot(),
                    command.counterpartyNameSnapshot(),
                    command.handlerStaffCode(),
                    command.handlerStaffNameSnapshot(),
                    command.occurredTime(),
                    command.settlementMethodCode(),
                    command.businessTypeCode(),
                    command.documentStatusCode(),
                    command.amount(),
                    command.sourceDocumentNo(),
                    command.sourceOrderNo(),
                    command.paymentSerialNo(),
                    command.bankAccountName(),
                    command.bankName(),
                    command.bankAccountNo(),
                    command.submittedAt(),
                    command.confirmedAt(),
                    command.sourceAttachmentKeys(),
                    command.voucherKeys(),
                    List.of(),
                    command.remark(),
                    revision,
                    "TEST",
                    Instant.now(),
                    "TEST",
                    Instant.now());
        }

        private static SalesRefundRecordDetailView refund(
                Long id, String refundNo, SalesRefundRecordCommand command, int revision) {
            return new SalesRefundRecordDetailView(
                    id,
                    refundNo,
                    command.orderId(),
                    "DD202608040001",
                    1L,
                    "KH202608040001",
                    "测试客户",
                    command.refundStaffCode(),
                    command.refundStaffNameSnapshot(),
                    command.refundTime(),
                    command.refundMethodCode(),
                    command.refundStatusCode(),
                    command.refundAmount(),
                    command.voucherKeys(),
                    command.remark(),
                    revision,
                    "TEST",
                    Instant.now(),
                    "TEST",
                    Instant.now());
        }

        private static SalesShipmentDetailView shipment(
                Long id, String shipmentNo, SalesShipmentCommand command, int revision) {
            BigDecimal totalQuantity =
                    command.lines().stream()
                            .map(
                                    line ->
                                            line.shippedQuantity() == null
                                                    ? BigDecimal.ZERO
                                                    : line.shippedQuantity())
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
            List<SalesShipmentLineView> lines =
                    command.lines().stream()
                            .map(
                                    line ->
                                            new SalesShipmentLineView(
                                                    1L,
                                                    line.salesOrderLineId(),
                                                    1,
                                                    line.productId(),
                                                    line.productVariantId(),
                                                    line.productCodeSnapshot(),
                                                    line.skuCodeSnapshot(),
                                                    line.productNameSnapshot(),
                                                    line.specificationSnapshot(),
                                                    line.unitCode(),
                                                    line.shippedQuantity(),
                                                    line.remark()))
                            .toList();
            return new SalesShipmentDetailView(
                    id,
                    shipmentNo,
                    command.connectorId(),
                    command.sourceSystemCode(),
                    command.sourceDocumentNo(),
                    command.salesOrderId(),
                    "DD202608040001",
                    1L,
                    "KH202608040001",
                    "测试客户",
                    "13800000000",
                    null,
                    null,
                    command.warehouseId(),
                    command.stockOutOrderId(),
                    command.stockOutNo(),
                    command.shipmentStatusCode(),
                    command.logisticsCompany(),
                    command.trackingNo(),
                    command.shipTime(),
                    totalQuantity,
                    command.remark(),
                    revision,
                    "TEST",
                    Instant.now(),
                    "TEST",
                    Instant.now(),
                    lines);
        }
    }

    private static final class FakeHrDhbStaffSyncClient implements HrDhbStaffSyncClient {
        @Override
        public List<com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch.Outcome> reconcileBindings(
                CallerIdentity caller, com.rigour.hr.api.v1.model.DhbEmployeeBindingBatch batch) {
            return List.of();
        }
        @Override
        public List<ResolvedEmployee> resolve(
                CallerIdentity caller,
                String sourceTenantKey,
                List<String> sourceStaffIds,
                List<String> sourceStaffNames) {
            if (sourceStaffNames != null && sourceStaffNames.contains("刘彦")) {
                return List.of(
                        new ResolvedEmployee(
                                sourceTenantKey, null, "RY202608220001", "刘彦", "ACTIVE"));
            }
            return List.of();
        }
    }

    private SyncTaskView orderTaskFor(UUID tenantId, UUID connectorId) {
        return store.syncTasks(tenantId).stream()
                .filter(
                        task ->
                                connectorId.equals(task.connectorId())
                                        && "ORDER".equals(task.objectType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("默认ORDER同步任务不存在"));
    }

    private UUID connectorIdFromTask(UUID tenantId, String taskCode) {
        IntegrationSyncTaskEntity row =
                first(
                        syncTaskMapper.selectList(
                                Wrappers.<IntegrationSyncTaskEntity>query()
                                        .eq("tenant_id", bin(tenantId))
                                        .eq("task_code", taskCode)
                                        .last("LIMIT 1")));
        return row == null ? null : IntegrationUuidCodec.decode(row.connectorId);
    }

    private UUID connectorIdFromRawLanding(UUID tenantId, String sourceId) {
        IntegrationRawLandingEntity row =
                first(
                        rawLandingMapper.selectList(
                                Wrappers.<IntegrationRawLandingEntity>query()
                                        .eq("tenant_id", bin(tenantId))
                                        .eq("source_id", sourceId)
                                        .last("LIMIT 1")));
        return row == null ? null : IntegrationUuidCodec.decode(row.connectorId);
    }

    private UUID connectorIdFromOrderMirror(UUID tenantId, String sourceOrderId) {
        IntegrationOrderMirrorEntity row =
                first(
                        orderMirrorMapper.selectList(
                                Wrappers.<IntegrationOrderMirrorEntity>query()
                                        .eq("tenant_id", bin(tenantId))
                                        .eq("source_order_id", sourceOrderId)
                                        .last("LIMIT 1")));
        return row == null ? null : IntegrationUuidCodec.decode(row.connectorId);
    }

    private DhbConnectorEntity connectorRow(UUID tenantId, UUID connectorId) {
        return first(
                connectorMapper.selectList(
                        Wrappers.<DhbConnectorEntity>query()
                                .eq("tenant_id", bin(tenantId))
                                .eq("id", bin(connectorId))
                                .last("LIMIT 1")));
    }

    private void updateTask(UUID taskId, String column, Object value) {
        syncTaskMapper.update(
                null,
                Wrappers.<IntegrationSyncTaskEntity>update()
                        .set(column, value)
                        .eq("id", bin(taskId)));
    }

    private long rawLandingCount(UUID tenantId) {
        return rawLandingMapper.selectCount(
                Wrappers.<IntegrationRawLandingEntity>query().eq("tenant_id", bin(tenantId)));
    }

    private long rawLandingCount(UUID tenantId, String sourceId) {
        return rawLandingMapper.selectCount(
                Wrappers.<IntegrationRawLandingEntity>query()
                        .eq("tenant_id", bin(tenantId))
                        .eq("source_id", sourceId));
    }

    private Set<UUID> rawLandingConnectors(UUID tenantId, String sourceId) {
        return rawLandingMapper
                .selectList(
                        Wrappers.<IntegrationRawLandingEntity>query()
                                .eq("tenant_id", bin(tenantId))
                                .eq("source_id", sourceId))
                .stream()
                .map(row -> IntegrationUuidCodec.decode(row.connectorId))
                .collect(java.util.stream.Collectors.toSet());
    }

    private long orderMirrorCount(UUID tenantId) {
        return orderMirrorMapper.selectCount(
                Wrappers.<IntegrationOrderMirrorEntity>query().eq("tenant_id", bin(tenantId)));
    }

    private long orderMirrorCount(UUID tenantId, String sourceOrderId) {
        return orderMirrorMapper.selectCount(
                Wrappers.<IntegrationOrderMirrorEntity>query()
                        .eq("tenant_id", bin(tenantId))
                        .eq("source_order_id", sourceOrderId));
    }

    private Set<UUID> orderMirrorConnectors(UUID tenantId, String sourceOrderId) {
        return orderMirrorMapper
                .selectList(
                        Wrappers.<IntegrationOrderMirrorEntity>query()
                                .eq("tenant_id", bin(tenantId))
                                .eq("source_order_id", sourceOrderId))
                .stream()
                .map(row -> IntegrationUuidCodec.decode(row.connectorId))
                .collect(java.util.stream.Collectors.toSet());
    }

    private long outboxEventCount(UUID tenantId) {
        return outboxEventMapper.selectCount(
                Wrappers.<IntegrationOutboxEventEntity>query().eq("tenant_id", bin(tenantId)));
    }

    private long outboxEventCount(UUID tenantId, String eventType) {
        return outboxEventMapper.selectCount(
                Wrappers.<IntegrationOutboxEventEntity>query()
                        .eq("tenant_id", bin(tenantId))
                        .eq("event_type", eventType));
    }

    private long externalMappingCount(UUID tenantId, String sourceObjectType) {
        return externalObjectMappingMapper.selectCount(
                Wrappers.<ExternalObjectMappingEntity>query()
                        .eq("tenant_id", bin(tenantId))
                        .eq("source_object_type", sourceObjectType));
    }

    private IntegrationSyncCheckpointEntity checkpoint(UUID tenantId, UUID taskId) {
        return first(
                checkpointMapper.selectList(
                        Wrappers.<IntegrationSyncCheckpointEntity>query()
                                .eq("tenant_id", bin(tenantId))
                                .eq("task_id", bin(taskId))
                                .last("LIMIT 1")));
    }

    private static byte[] bin(UUID value) {
        return IntegrationUuidCodec.encode(value);
    }

    private static <T> T first(List<T> rows) {
        return rows == null || rows.isEmpty() ? null : rows.getFirst();
    }
}
