package com.rigour.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rigour.merchant.api.v1.model.ExternalCrmCustomerRowCommand;
import com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand;
import com.rigour.merchant.application.service.CrmCustomerQueryService;
import com.rigour.merchant.application.port.out.CrmCustomerQueryStore;
import com.rigour.merchant.application.port.out.CrmInternalCustomerStore;
import com.rigour.merchant.application.port.out.CrmMasterDataStore;
import com.rigour.merchant.application.port.out.CrmMasterDataStore.ImportResult;
import com.rigour.merchant.application.port.out.CrmMasterDataStore.RunStatistics;
import com.rigour.merchant.application.port.out.DhbCrmMasterDataClient.SourceRecord;
import com.rigour.merchant.domain.model.CrmMasterDataObjectType;
import com.rigour.merchant.infrastructure.persistence.CrmUuidCodec;
import com.rigour.shared.core.code.BusinessCodeGenerator;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.context.TestAuthorizationContext;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class CrmApplicationTests {

    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_crm")
                    .withUsername("rigour_crm_test")
                    .withPassword("rigour_crm_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private com.rigour.merchant.application.port.out.CustomerShippingAddressStore shippingStore;

    @Autowired private CrmMasterDataStore store;

    @Autowired private CrmCustomerQueryStore queryStore;

    @Autowired private CrmCustomerQueryService queryService;

    @Autowired private CrmInternalCustomerStore internalCustomerStore;

    @Autowired
    private com.rigour.merchant.application.port.out.CustomerAuthorityProjectionStore
            authorityProjection;

    @Autowired
    private com.rigour.merchant.application.port.out.AnalyticsSourceSnapshotStore sourceSnapshot;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"西安市,乌鲁木齐市", "石家庄,唐山市"})
    void sourceSyncFillsFromAreaIdAndPreservesExisting(String department, String areaName) {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        seedHistoricalArea(tenant, connector, actor, "CITY", areaName);
        queryStore.createCustomerArea(tenant, "EMP-CITY", new CrmCustomerAreaCommand(department, null, "ACTIVE", 0, 1), actor);
        org.mockito.Mockito.when(employeeClient.owner(tenant.toString(), "EMP-PRIMARY"))
                .thenReturn(new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                        "EMP-PRIMARY", "本系统员工", true, null, 1, 12L, department, List.of(), 1, 1));
        var type = CrmMasterDataObjectType.CUSTOMER;
        var record = customerRecordWithTypeArea("TYPE-1", "CITY");
        UUID run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        var first = jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(first).containsEntry("region_code", "CITY").containsEntry("region_name", areaName);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer_responsibility_history WHERE tenant_id=? AND reason LIKE '归属地区为空%';", Integer.class, tenant.toString())).isEqualTo(1);
        // 已绑定且来源未变的客户也能补空；随后重放不会反复改地区版本。
        jdbcTemplate.update("UPDATE crm_customer SET region_code=NULL,region_name=NULL WHERE tenant_id=?", tenant.toString());
        assertThat(store.pendingCustomerRecords(tenant, connector)).extracting(SourceRecord::sourceId).containsExactly(record.sourceId());
        run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        var repaired = jdbcTemplate.queryForMap("SELECT region_code,region_name,region_revision,revision,business_created_at FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(repaired).containsEntry("region_code", "CITY");
        assertThat(store.pendingCustomerRecords(tenant, connector)).isEmpty();
        run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        assertThat(jdbcTemplate.queryForMap("SELECT region_code,region_name,region_revision,revision,business_created_at FROM crm_customer WHERE tenant_id=?", tenant.toString())).isEqualTo(repaired);
        jdbcTemplate.update("UPDATE crm_customer SET region_code='MANUAL',region_name='人工地区' WHERE tenant_id=?", tenant.toString());
        run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?", String.class, tenant.toString())).isEqualTo("MANUAL");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"OTHER_TENANT", "NO_MAPPING", "INACTIVE_PARENT", "ABSENT"})
    void regionRequiresPresentIdMappingAndActiveParentsInSameTenant(String problem) {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        UUID areaTenant = "OTHER_TENANT".equals(problem) ? UUID.randomUUID() : tenant;
        queryStore.createCustomerArea(areaTenant, "PARENT", new CrmCustomerAreaCommand("陕西省", null, "ACTIVE", 0, 1), actor);
        seedHistoricalArea(areaTenant, connector, actor, "CITY", "西安市");
        jdbcTemplate.update("UPDATE crm_customer_area SET parent_area_code='PARENT' WHERE tenant_id=UUID_TO_BIN(?) AND area_code='CITY'", areaTenant.toString());
        if ("ABSENT".equals(problem))
            jdbcTemplate.update("UPDATE crm_source_binding SET source_presence='ABSENT' WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='CITY'", tenant.toString());
        if ("INACTIVE_PARENT".equals(problem)) jdbcTemplate.update("UPDATE crm_customer_area SET status='INACTIVE' WHERE tenant_id=UUID_TO_BIN(?) AND area_code='PARENT'", tenant.toString());
        org.mockito.Mockito.when(employeeClient.owner(tenant.toString(), "EMP-PRIMARY"))
                .thenReturn(new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                        "EMP-PRIMARY", "本系统员工", true, null, 1, 12L, "西安市", List.of(), 1, 1));
        var type = CrmMasterDataObjectType.CUSTOMER; UUID run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, customerRecordWithTypeArea("TYPE-1", "NO_MAPPING".equals(problem) ? "UNKNOWN" : "CITY")));
        assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?", String.class, tenant.toString())).isNull();
    }

    @Test
    void mergedCustomerWithDifferentSourceAreaIdsStaysUnassignedOnReplay() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        seedHistoricalArea(tenant, connector, actor, "44096", "苏州市");
        seedHistoricalArea(tenant, connector, actor, "44947", "无锡市");
        var record = customerRecordWithTypeArea("TYPE-1", "44096");
        var type = CrmMasterDataObjectType.CUSTOMER;
        var run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        jdbcTemplate.update("UPDATE crm_customer SET region_code=NULL,region_name=NULL WHERE tenant_id=?", tenant.toString());
        jdbcTemplate.update("""
                INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,
                    source_object_id,target_type,target_id,binding_status,primary_customer_source_id,
                    source_fields_json,source_payload_hash,synced_at,created_time,updated_time)
                VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER',
                    'SECONDARY','PARTY',?,'RESOLVED',?,JSON_OBJECT('clientArea','44947'),REPEAT('0',64),
                    UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), tenant.toString(), connector.toString(),
                customerTargetId(tenant, connector), record.sourceId());
        org.mockito.Mockito.when(employeeClient.owner(tenant.toString(), "EMP-PRIMARY"))
                .thenReturn(new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                        "EMP-PRIMARY", "本系统员工", true, null, 1, 34L, "无锡市", List.of(), 1, 1));
        run = start(tenant, connector, actor, type);
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
        assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?",
                String.class, tenant.toString())).isNull();
    }

    @Test
    void combinedDepartmentUsesBoundSourceCityWhenCustomerRegionIsMissing() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var city = seedHistoricalArea(tenant, connector, actor, "44095", "深圳市");
        org.mockito.Mockito.when(employeeClient.owner(tenant.toString(), "EMP-PRIMARY"))
                .thenReturn(new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                        "EMP-PRIMARY", "本系统员工", true, null, 1, 36L, "中山/珠海", List.of(), 1, 1));
        var base = customerRecordWithTypeArea("TYPE-1", "44095");
        var fields = new LinkedHashMap<>(base.sourceFields());
        fields.put("clientAreaName", "深圳市");
        var record = new SourceRecord(base.sourceId(), base.sourceCode(), base.sourceName(),
                base.sourceStatus(), base.sourceCreatedAt(), base.sourceUpdatedAt(), fields);
        var type = CrmMasterDataObjectType.CUSTOMER;
        for (int replay = 0; replay < 2; replay++) {
            var run = start(tenant, connector, actor, type);
            finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, record));
            assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?",
                    String.class, tenant.toString())).isEqualTo(city.code());
        }
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer_responsibility_history"
                + " WHERE tenant_id=? AND new_region_code=?", Integer.class, tenant.toString(), city.code())).isOne();
    }

    @Test
    void importedAreaAtRevisionZeroCanMoveWithoutChangingCustomerReferences() {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID(), connector = UUID.randomUUID();
        queryStore.createCustomerArea(tenant, "HEBEI", new CrmCustomerAreaCommand("河北省", null, "ACTIVE", 0, 1), actor);
        var city = seedHistoricalArea(tenant, connector, actor, "44099", "唐山");
        jdbcTemplate.update("UPDATE crm_customer_area SET revision=0 WHERE id=UUID_TO_BIN(?)", city.id().toString());
        var source = new SourceRecord("44099", null, "新名称", null, null, null,
                Map.of("AreaID", "44099", "AreaName", "新名称"));
        var bindingBefore = jdbcTemplate.queryForMap("SELECT source_object_id,HEX(connector_id),HEX(target_id),binding_status FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND target_id=UUID_TO_BIN(?)", tenant.toString(), city.id().toString());
        jdbcTemplate.update("INSERT INTO crm_customer(tenant_id,customer_code,customer_name,region_code,status_code,revision,created_time,updated_time,deleted) VALUES(?, 'KEEP', '已有客户', ?, 'ACTIVE', 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)", tenant.toString(), city.code());
        var customerBefore = jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=? AND customer_code='KEEP'", tenant.toString());
        var command = new CrmCustomerAreaCommand("唐山", "HEBEI", "ACTIVE", 0, 0, " 1031 ");
        TestAuthorizationContext.set(new CallerIdentity("TENANT", actor, tenant, actor, null,
                UUID.randomUUID(), 0, 0, 0, java.util.Set.of(), java.util.Set.of("crm:customer:write")));
        try {
            var edited = queryService.updateCustomerArea(city.id(), command);
            assertThat(edited.id()).isEqualTo(city.id());
            assertThat(edited.code()).isEqualTo(city.code());
            assertThat(edited.parentCode()).isEqualTo("HEBEI");
            assertThat(edited.revision()).isEqualTo(1L);
            assertThat(edited.sourceCode()).isEqualTo("1031");
            assertThat(edited.sourceLinked()).isTrue();
            assertThatThrownBy(() -> queryService.updateCustomerArea(city.id(), command))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        } finally {
            TestAuthorizationContext.clear();
        }
        UUID nextRun = start(tenant, connector, actor, CrmMasterDataObjectType.CUSTOMER_AREA);
        assertThatThrownBy(() -> store.importRecord(tenant, connector, nextRun,
                CrmMasterDataObjectType.CUSTOMER_AREA, source)).hasMessageContaining("已停用同步");
        var afterSync = queryStore.customerAreas(tenant, 0, 200, "唐山").items().getFirst();
        assertThat(afterSync.id()).isEqualTo(city.id());
        assertThat(afterSync.parentCode()).isEqualTo("HEBEI");
        assertThat(afterSync.revision()).isEqualTo(1L);
        assertThat(afterSync.sourceCode()).isEqualTo("1031");
        assertThat(afterSync.sourceLinked()).isTrue();
        assertThat(jdbcTemplate.queryForMap("SELECT source_object_id,HEX(connector_id),HEX(target_id),binding_status FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND target_id=UUID_TO_BIN(?)", tenant.toString(), city.id().toString())).isEqualTo(bindingBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT ownership_state FROM crm_customer_area WHERE id=UUID_TO_BIN(?)", String.class, city.id().toString())).isEqualTo("INTERNAL_PRIMARY");
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=? AND customer_code='KEEP'", tenant.toString())).isEqualTo(customerBefore);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(ints = {-1})
    void areaUpdateRejectsMissingOrNegativeRevisionAsBadRequest(Integer revision) {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID();
        TestAuthorizationContext.set(new CallerIdentity("TENANT", actor, tenant, actor, null,
                UUID.randomUUID(), 0, 0, 0, java.util.Set.of(), java.util.Set.of("crm:customer:write")));
        try {
            assertThatThrownBy(() -> queryService.updateCustomerArea(UUID.randomUUID(),
                    new CrmCustomerAreaCommand("唐山", null, "ACTIVE", revision, 0)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
        } finally {
            TestAuthorizationContext.clear();
        }
    }

    @Test
    void areaSourceCodeMaintenancePreservesOmittedValueAndChecksTenantDuplicates() {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID();
        var first = queryStore.createCustomerArea(tenant, "CITY_A", new CrmCustomerAreaCommand("城市甲", null, "ACTIVE", 0, 0, "1031"), actor);
        var second = queryStore.createCustomerArea(tenant, "CITY_B", new CrmCustomerAreaCommand("城市乙", null, "ACTIVE", 0, 0), actor);
        assertThat(first.sourceCode()).isEqualTo("1031");
        assertThat(first.sourceLinked()).isFalse();
        queryStore.createCustomerArea(UUID.randomUUID(), "OTHER_TENANT", new CrmCustomerAreaCommand("其他租户", null, "ACTIVE", 0, 0, "1031"), actor);
        TestAuthorizationContext.set(new CallerIdentity("TENANT", actor, tenant, actor, null,
                UUID.randomUUID(), 0, 0, 0, java.util.Set.of(), java.util.Set.of("crm:customer:write")));
        try {
            assertThatThrownBy(() -> queryService.updateCustomerArea(second.id(), new CrmCustomerAreaCommand("城市乙", null, "ACTIVE", 1, 0, "1031")))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
            assertThatThrownBy(() -> queryService.createCustomerArea(new CrmCustomerAreaCommand("城市丙", null, "ACTIVE", 0, 0, "1031")))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
            var legacyUpdate = queryService.updateCustomerArea(first.id(), new CrmCustomerAreaCommand("城市甲", null, "ACTIVE", 1, 2));
            assertThat(legacyUpdate.sourceCode()).isEqualTo("1031");
            var cleared = queryService.updateCustomerArea(first.id(), new CrmCustomerAreaCommand("城市甲", null, "ACTIVE", 2, 2, " "));
            assertThat(cleared.sourceCode()).isNull();
            assertThat(cleared.sourceLinked()).isFalse();
            assertThatThrownBy(() -> queryService.updateCustomerArea(first.id(), new CrmCustomerAreaCommand("城市甲", null, "ACTIVE", 3, 2, "1".repeat(129))))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
        } finally {
            TestAuthorizationContext.clear();
        }
        assertThat(queryStore.customerAreas(tenant, 0, 200, null).items()).hasSize(2);
    }

    @Test
    void areaMaintenancePreservesCustomerReferencesAndExposesSortAndAudit() {
        UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID();
        var root = queryStore.createCustomerArea(tenant, "ROOT", new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("全国", null, "ACTIVE", 0, 1), actor);
        var city = queryStore.createCustomerArea(tenant, "CITY", new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("杭州", "ROOT", "ACTIVE", 0, 20), actor);
        jdbcTemplate.update("INSERT INTO crm_customer(tenant_id,customer_code,customer_name,region_code,status_code,revision,created_time,updated_time,deleted) VALUES(?, 'KEEP', '已有客户', 'CITY', 'ACTIVE', 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)", tenant.toString());
        var edited = queryStore.updateCustomerArea(tenant, city.id(), new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("杭州市", "ROOT", "ACTIVE", 1, 2), actor);
        assertThat(edited.code()).isEqualTo("CITY");
        assertThat(edited.sortOrder()).isEqualTo(2);
        assertThat(edited.createdBy()).isEqualTo(actor.toString());
        assertThat(edited.updatedBy()).isEqualTo(actor.toString());
        assertThat(edited.createdTime()).isNotNull();
        assertThat(edited.updatedTime()).isNotNull();
        assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=? AND customer_code='KEEP'", String.class, tenant.toString())).isEqualTo("CITY");
        var page = queryStore.customerAreas(tenant, 0, 200, null);
        assertThat(page.items()).extracting(com.rigour.merchant.api.v1.model.DictionaryView::code).containsExactly("ROOT", "CITY");
        assertThat(page.items().get(1).sortOrder()).isEqualTo(2);
        assertThat(page.items().get(1).createdTime()).isNotNull();
        assertThatThrownBy(() -> queryStore.updateCustomerArea(tenant, root.id(), new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("全国", "CITY", "ACTIVE", 1, 1), actor)).hasMessageContaining("循环");
        assertThatThrownBy(() -> queryStore.deleteCustomerArea(tenant, city.id(), 2, actor)).hasMessageContaining("引用");

    }

    @Test
    void sourceSnapshotContractUsesOnlyKnownTenantDatasets() {
        String emptyTenant = java.util.UUID.randomUUID().toString();
        for (String dataset :
                java.util.List.of(
                        "CRM_CONTACT",
                        "CRM_CUSTOMER",
                        "CRM_CUSTOMER_AREA",
                        "CRM_CUSTOMER_POLICY",
                        "CRM_CUSTOMER_TYPE")) {
            var page = sourceSnapshot.page(emptyTenant, dataset, "");
            assertThat(page.items()).isEmpty();
            assertThat(page.version()).isEqualTo(sourceSnapshot.version(emptyTenant, dataset));
        }
        assertThatThrownBy(() -> sourceSnapshot.page(emptyTenant, "iam_user", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void authorityExportReadsOnlyCurrentTenantAndDetectsRegionChanges() {
        String tenant = UUID.randomUUID().toString(), other = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "INSERT INTO"
                    + " crm_customer(tenant_id,customer_code,customer_name,owner_employee_code,region_code)"
                    + " VALUES(?,'BI-C','客户','EMP-A','HZ'),(?,'BI-X','其他','EMP-B','NB')",
                tenant,
                other);
        jdbcTemplate.update(
                "INSERT INTO"
                    + " crm_customer_area(id,tenant_id,area_code,area_name,parent_area_code,created_time,updated_time)"
                    + " VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),'ZJ','浙江',NULL,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),(UUID_TO_BIN(?),UUID_TO_BIN(?),'HZ','杭州','ZJ',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                UUID.randomUUID().toString(),
                tenant,
                UUID.randomUUID().toString(),
                tenant);
        var page = authorityProjection.page(tenant, 0, 1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().get("employeeCode")).isEqualTo("EMP-A");
        assertThat(page.items().getFirst().get("regionPath")).isEqualTo(List.of("ZJ", "HZ"));
        long id = ((Number) page.items().getFirst().get("id")).longValue();
        assertThat(authorityProjection.page(tenant, id, 1).items()).isEmpty();
        jdbcTemplate.update(
                "UPDATE crm_customer_area SET revision=revision+1,parent_area_code=NULL WHERE"
                    + " tenant_id=UUID_TO_BIN(?) AND area_code='HZ'",
                tenant);
        assertThat(authorityProjection.version(tenant)).isNotEqualTo(page.version());
        assertThat(authorityProjection.page(tenant, 0, 1).items().getFirst().get("regionPath"))
                .isEqualTo(List.of("HZ"));
    }

    @Test
    void contextLoadsAndMigratesAllCrmTables() {
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM information_schema.tables
                                 WHERE table_schema = DATABASE() AND table_name LIKE 'crm\\_%'
                                """,
                                Integer.class))
                .isEqualTo(108);
        assertThat(
                        jdbcTemplate.queryForList(
                                """
                                SELECT table_name FROM information_schema.tables
                                 WHERE table_schema = DATABASE() AND table_name LIKE 'crm\\_%'
                                """,
                                String.class))
                .contains(
                        "crm_customer_sync_job",
                        "crm_store",
                        "crm_store_master",
                        "crm_store_identity",
                        "crm_store_lead",
                        "crm_store_lead_photo",
                        "crm_pool_policy",
                        "crm_segment_policy",
                        "crm_store_ownership",
                        "crm_store_summary",
                        "crm_source_store_link",
                        "crm_source_store_change",
                        "crm_store_event",
                        "crm_party",
                        "crm_customer_profile",
                        "crm_contact",
                        "crm_contact_person",
                        "crm_store_contact",
                        "crm_contact_method",
                        "crm_contact_change",
                        "crm_visit_contact",
                        "crm_visit_fieldwork",
                        "crm_wecom_identity",
                        "crm_wecom_sync",
                        "crm_wecom_relation",
                        "crm_wecom_store_request",
                        "crm_wecom_link_change",
                        "crm_store_business_progress",
                        "crm_address",
                        "crm_source_binding",
                        "crm_source_identity_alias",
                        "crm_sync_run",
                        "crm_sync_checkpoint",
                        "crm_customer_identity_guard",
                        "crm_sync_lock");
        assertThat(jdbcTemplate.queryForList("""
                SELECT CONCAT(table_name, '.', column_name) FROM information_schema.columns
                 WHERE table_schema=DATABASE()
                   AND ((table_name='crm_match_source' AND column_name='branch_key' AND is_nullable='NO')
                     OR (table_name='crm_source_store_link' AND column_name='match_source_id' AND is_nullable='YES')
                     OR (table_name='crm_store_lead' AND column_name='location_pending' AND column_default='0')
                     OR (table_name='crm_store_master' AND column_name='creation_source' AND column_default='UNKNOWN')
                     OR (table_name='crm_store_summary' AND column_name IN ('linked_first_order_at','linked_last_order_at')
                          AND is_nullable='YES'))
                """, String.class)).containsExactlyInAnyOrder(
                        "crm_match_source.branch_key", "crm_source_store_link.match_source_id",
                        "crm_store_lead.location_pending", "crm_store_master.creation_source",
                        "crm_store_summary.linked_first_order_at", "crm_store_summary.linked_last_order_at");
        // V9 仅解除旧员工表关联；物理清理属于备份切流后的 DBA 流程，不在 Flyway 测试中执行。
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*) FROM information_schema.tables
 WHERE table_schema = DATABASE() AND table_name = 'crm_external_staff'
""",
                                Integer.class))
                .isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM information_schema.columns
                                 WHERE table_schema=DATABASE() AND table_name='crm_sales_assignment'
                                   AND column_name='external_staff_id'
                                """,
                                Integer.class))
                .isZero();
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM information_schema.columns
                                 WHERE table_schema=DATABASE() AND table_name='crm_sync_run'
                                   AND column_name='source_task_id'
                                """,
                                Integer.class))
                .isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT COUNT(*) FROM information_schema.table_constraints
                                 WHERE constraint_schema=DATABASE() AND table_name='crm_sync_run'
                                   AND constraint_name='chk_crm_sync_run_skipped_terminal'
                                """,
                                Integer.class))
                .isEqualTo(1);
    }

    @Test
    void persistsFinishedSkipAuditAndRecoversOnlyExpiredUnownedRun() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID sourceTaskId = UUID.randomUUID();
        String longCode = "x".repeat(80);
        String longReason = "first\r\nsecond" + "x".repeat(2100);

        UUID skippedRun =
                store.recordSkippedRun(
                        tenantId,
                        connectorId,
                        sourceTaskId,
                        CrmMasterDataObjectType.CUSTOMER,
                        100,
                        longCode,
                        longReason);
        Map<String, Object> skipped =
                jdbcTemplate.queryForMap(
                        """
                        SELECT status,source_task_id,error_code,error_message,finished_at
                          FROM crm_sync_run WHERE tenant_id=? AND id=?
                        """,
                        CrmUuidCodec.encode(tenantId),
                        CrmUuidCodec.encode(skippedRun));
        assertThat(skipped).containsEntry("status", "SKIPPED");
        assertThat(CrmUuidCodec.decode((byte[]) skipped.get("source_task_id")))
                .isEqualTo(sourceTaskId);
        assertThat(String.valueOf(skipped.get("error_code"))).hasSize(64);
        assertThat(String.valueOf(skipped.get("error_message")))
                .hasSize(2000)
                .doesNotContain("\r", "\n");
        assertThat(skipped.get("finished_at")).isNotNull();
        assertThatThrownBy(
                        () ->
                                jdbcTemplate.update(
                                        """
INSERT INTO crm_sync_run(
    id,tenant_id,connector_id,source_system,object_type,trigger_type,
    sync_mode,status,page_size,max_pages,fetched_count,created_count,
    changed_count,repaired_count,duplicate_count,absent_count,rejected_count,
    started_at,created_time,updated_time)
VALUES (?,?,?,'DINGHUOBAO','CUSTOMER','SCHEDULED','FULL','SKIPPED',
        500,100,0,0,0,0,0,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
""",
                                        CrmUuidCodec.encode(UUID.randomUUID()),
                                        CrmUuidCodec.encode(tenantId),
                                        CrmUuidCodec.encode(connectorId)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("chk_crm_sync_run_skipped_terminal");

        UUID staleRun =
                store.startRun(
                        tenantId,
                        connectorId,
                        null,
                        sourceTaskId,
                        CrmMasterDataObjectType.ADDRESS,
                        100,
                        "SCHEDULED");
        jdbcTemplate.update(
                """
                UPDATE crm_sync_run SET updated_time=UTC_TIMESTAMP(6)-INTERVAL 3 HOUR
                 WHERE tenant_id=? AND id=?
                """,
                CrmUuidCodec.encode(tenantId),
                CrmUuidCodec.encode(staleRun));
        jdbcTemplate.update(
                """
                UPDATE crm_sync_lock SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND
                 WHERE tenant_id=? AND run_id=?
                """,
                CrmUuidCodec.encode(tenantId),
                CrmUuidCodec.encode(staleRun));

        UUID replacement =
                store.startRun(
                        tenantId,
                        connectorId,
                        null,
                        UUID.randomUUID(),
                        CrmMasterDataObjectType.ADDRESS,
                        100,
                        "SCHEDULED");

        assertThat(
                        jdbcTemplate.queryForMap(
                                """
                                SELECT status,error_code,finished_at FROM crm_sync_run
                                 WHERE tenant_id=? AND id=?
                                """,
                                CrmUuidCodec.encode(tenantId),
                                CrmUuidCodec.encode(staleRun)))
                .containsEntry("status", "FAILED")
                .containsEntry("error_code", "STALE_RUN_RECOVERED")
                .satisfies(row -> assertThat(row.get("finished_at")).isNotNull());
        store.failRun(
                tenantId,
                connectorId,
                replacement,
                new RunStatistics(0, 0, 0, 0, 0, 0, 0, 0),
                new IllegalStateException("test cleanup"));

        UUID ownedRun =
                store.startRun(
                        tenantId,
                        connectorId,
                        null,
                        sourceTaskId,
                        CrmMasterDataObjectType.ADDRESS,
                        100,
                        "SCHEDULED");
        jdbcTemplate.update(
                """
                UPDATE crm_sync_run SET updated_time=UTC_TIMESTAMP(6)-INTERVAL 3 HOUR
                 WHERE tenant_id=? AND id=?
                """,
                CrmUuidCodec.encode(tenantId),
                CrmUuidCodec.encode(ownedRun));

        assertThatThrownBy(
                        () ->
                                store.startRun(
                                        tenantId,
                                        connectorId,
                                        null,
                                        UUID.randomUUID(),
                                        CrmMasterDataObjectType.ADDRESS,
                                        100,
                                        "SCHEDULED"))
                .hasMessageContaining("已有同步任务运行");
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT status FROM crm_sync_run WHERE tenant_id=? AND id=?
                                """,
                                String.class,
                                CrmUuidCodec.encode(tenantId),
                                CrmUuidCodec.encode(ownedRun)))
                .isEqualTo("RUNNING");
        store.failRun(
                tenantId,
                connectorId,
                ownedRun,
                new RunStatistics(0, 0, 0, 0, 0, 0, 0, 0),
                new IllegalStateException("test cleanup"));
    }

    @Test
    void createsChangesSkipsAndRepairsCustomerProjection() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        SourceRecord initial = customerRecord("示例客户");

        UUID firstRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult created =
                store.importRecord(
                        tenantId, connectorId, firstRun, CrmMasterDataObjectType.CUSTOMER, initial);
        finish(tenantId, connectorId, firstRun, CrmMasterDataObjectType.CUSTOMER, created);
        byte[] partyId = customerTargetId(tenantId, connectorId);

        assertThat(created.created()).isEqualTo(1);
        assertThat(partyVersion(tenantId, partyId)).isZero();
        assertThat(queryStore.customers(tenantId, 0, 20, "C-001", null).items())
                .singleElement()
                .satisfies(
                        customer -> {
                            assertThat(customer.name()).isEqualTo("示例客户");
                            assertThat(customer.phone()).isEqualTo("13800000000");
                            assertThat(customer.sourceStatus()).isEqualTo("T");
                        });

        UUID duplicateRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult duplicate =
                store.importRecord(
                        tenantId,
                        connectorId,
                        duplicateRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        initial);
        finish(tenantId, connectorId, duplicateRun, CrmMasterDataObjectType.CUSTOMER, duplicate);

        assertThat(duplicate.duplicates()).isEqualTo(1);
        assertThat(partyVersion(tenantId, partyId)).isZero();

        SourceRecord changedRecord = customerRecord("示例客户（已更新）");
        UUID changedRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult changed =
                store.importRecord(
                        tenantId,
                        connectorId,
                        changedRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        changedRecord);
        finish(tenantId, connectorId, changedRun, CrmMasterDataObjectType.CUSTOMER, changed);

        assertThat(changed.changed()).isEqualTo(1);
        assertThat(partyVersion(tenantId, partyId)).isEqualTo(1);
        assertThat(queryStore.customer(tenantId, CrmUuidCodec.decode(partyId)).name())
                .isEqualTo("示例客户（已更新）");

        SourceRecord partial =
                new SourceRecord(
                        "CLIENT-GUID-1",
                        null,
                        null,
                        null,
                        null,
                        null,
                        mapOf("clientGUID", "CLIENT-GUID-1", "futureField", 43, "_employeeBySourceId", initial.sourceFields().get("_employeeBySourceId")));
        UUID partialRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult partialChanged =
                store.importRecord(
                        tenantId,
                        connectorId,
                        partialRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        partial);
        finish(tenantId, connectorId, partialRun, CrmMasterDataObjectType.CUSTOMER, partialChanged);
        assertThat(queryStore.customer(tenantId, CrmUuidCodec.decode(partyId)))
                .satisfies(
                        customer -> {
                            assertThat(customer.name()).isEqualTo("示例客户（已更新）");
                            assertThat(customer.phone()).isEqualTo("13800000000");
                            assertThat(customer.sourceFields())
                                    .containsEntry("clientPhone", "13800000000")
                                    .containsEntry("futureField", 43);
                            assertThat(customer.source().clientGuid()).isEqualTo("CLIENT-GUID-1");
                            assertThat(customer.source().statusCode()).isEqualTo("T");
                        });

        jdbcTemplate.update(
                "DELETE FROM crm_customer_profile WHERE tenant_id=? AND party_id=?",
                CrmUuidCodec.encode(tenantId),
                partyId);
        UUID repairRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult repaired =
                store.importRecord(
                        tenantId,
                        connectorId,
                        repairRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        partial);
        finish(tenantId, connectorId, repairRun, CrmMasterDataObjectType.CUSTOMER, repaired);

        assertThat(repaired.repaired()).isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*) FROM crm_customer_profile WHERE tenant_id=? AND party_id=?
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId),
                                partyId))
                .isEqualTo(1);
        assertThat(partyVersion(tenantId, partyId)).as("修复缺失投影不应重复更新未变更的客户主表").isEqualTo(2);
    }

    @Test
    void keepsPrimaryAndSecondarySalesAssignmentsAndSourceStaffIds() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        UUID runId = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult result =
                store.importRecord(
                        tenantId,
                        connectorId,
                        runId,
                        CrmMasterDataObjectType.CUSTOMER,
                        customerRecordWithAssignments());
        finish(tenantId, connectorId, runId, CrmMasterDataObjectType.CUSTOMER, result);
        byte[] partyId = customerTargetId(tenantId, connectorId);

        assertThat(
                        jdbcTemplate.queryForList(
                                """
SELECT assignment_type,source_staff_id,employee_code,employee_name_snapshot,source_name_snapshot
  FROM crm_sales_assignment
 WHERE tenant_id=? AND party_id=? AND status='ACTIVE'
 ORDER BY assignment_type,source_staff_id
""",
                                CrmUuidCodec.encode(tenantId),
                                partyId))
                .extracting(
                        row -> row.get("assignment_type"),
                        row -> row.get("source_staff_id"),
                        row -> row.get("employee_code"),
                        row -> row.get("employee_name_snapshot"),
                        row -> row.get("source_name_snapshot"))
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "PRIMARY", "STAFF-PRIMARY", "RY202608220001", "张三", "张三"),
                        org.assertj.core.groups.Tuple.tuple(
                                "SECONDARY", "STAFF-SECONDARY", "RY202608220002", "李四", "李四"));
        assertThat(queryStore.customer(tenantId, CrmUuidCodec.decode(partyId)).salesAssignments())
                .extracting(
                        assignment ->
                                assignment.assignmentType()
                                        + ":"
                                        + assignment.employeeCode()
                                        + ":"
                                        + assignment.employeeName())
                .containsExactly("PRIMARY:RY202608220001:张三", "SECONDARY:RY202608220002:李四");
    }

    @Test
    void syncExternalStoreRowCreatesCustomerTypeProfileAndShippingAddress() {
        UUID tenantId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        Instant sourceCreatedAt = Instant.parse("2026-10-28T02:00:00Z");
        ExternalCrmCustomerRowCommand row =
                new ExternalCrmCustomerRowCommand(
                        null,
                        "FEISHU_STORE",
                        "SP1909",
                        "SP1909",
                        "BF台球俱乐部",
                        "樊明亚",
                        "17608432425",
                        "🏪门店信息库",
                        "商业球房",
                        null,
                        "长沙",
                        "芙蓉区万家丽中路一段3号建安新商汇",
                        null,
                        "樊明亚",
                        null,
                        "营业",
                        sourceCreatedAt,
                        sourceCreatedAt,
                        "hash-feishu-store-1",
                        "{\"门店属性\":\"商业球房\"}");

        var created =
                internalCustomerStore.syncExternalCustomers(
                        tenantId.toString(),
                        "FEISHU",
                        List.of(row),
                        actorId.toString(),
                        new BusinessCodeGenerator());

        assertThat(created.created()).isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT customer_code FROM crm_customer
 WHERE tenant_id=? AND source_system_code='FEISHU'
   AND source_tenant_key='FEISHU_STORE' AND source_customer_id='SP1909'
""",
                                String.class,
                                tenantId.toString()))
                .startsWith("CUS20261028");
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*) FROM crm_customer_type
 WHERE tenant_id=? AND type_name='商业球房' AND record_origin='FEISHU' AND deleted=0
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId)))
                .isEqualTo(1);
        byte[] partyId =
                jdbcTemplate.queryForObject(
                        """
                        SELECT party_id FROM crm_customer
                         WHERE tenant_id=? AND source_system_code='FEISHU'
                           AND source_tenant_key='FEISHU_STORE' AND source_customer_id='SP1909'
                        """,
                        byte[].class,
                        tenantId.toString());
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*)
  FROM crm_customer_profile cp
  JOIN crm_customer_type ct ON ct.tenant_id=cp.tenant_id AND ct.id=cp.customer_type_id
 WHERE cp.tenant_id=? AND cp.party_id=? AND ct.type_name='商业球房'
   AND cp.city_text='长沙' AND cp.deleted=0
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId),
                                partyId))
                .isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*)
  FROM crm_address a
  JOIN crm_contact c ON c.tenant_id=a.tenant_id AND c.id=a.contact_id
 WHERE a.tenant_id=? AND a.party_id=? AND a.address_type='SHIPPING'
   AND a.record_origin='FEISHU' AND a.full_address='芙蓉区万家丽中路一段3号建安新商汇'
   AND c.phone='17608432425' AND a.deleted=0
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId),
                                partyId))
                .isEqualTo(1);

        var unchanged =
                internalCustomerStore.syncExternalCustomers(
                        tenantId.toString(),
                        "FEISHU",
                        List.of(row),
                        actorId.toString(),
                        new BusinessCodeGenerator());

        assertThat(unchanged.unchanged()).isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*) FROM crm_address
 WHERE tenant_id=? AND party_id=? AND address_type='SHIPPING' AND record_origin='FEISHU'
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId),
                                partyId))
                .isEqualTo(1);
    }

    @Test
    void repairsInternalCustomerTypeWithoutOverwritingManuallyAssignedRegion() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        SourceRecord type =
                new SourceRecord(
                        "TYPE-1", "TYPE-1", "VIP", "T", null, null, mapOf("typeName", "VIP"));
        UUID typeRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER_TYPE);
        ImportResult typeResult =
                store.importRecord(
                        tenantId,
                        connectorId,
                        typeRun,
                        CrmMasterDataObjectType.CUSTOMER_TYPE,
                        type);
        finish(tenantId, connectorId, typeRun, CrmMasterDataObjectType.CUSTOMER_TYPE, typeResult);

        seedHistoricalArea(tenantId, connectorId, actorId, "AREA-1", "华东");
        queryStore.createCustomerArea(tenantId, "LOCAL-HZ",
                new CrmCustomerAreaCommand("杭州", null, "ACTIVE", 0, 1), actorId);

        SourceRecord customer = customerRecordWithTypeArea("TYPE-1", "AREA-1");
        UUID firstRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult created =
                store.importRecord(
                        tenantId,
                        connectorId,
                        firstRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        customer);
        finish(tenantId, connectorId, firstRun, CrmMasterDataObjectType.CUSTOMER, created);
        byte[] partyId = customerTargetId(tenantId, connectorId);

        Map<String, Object> createdRow = internalCustomerClassification(tenantId, partyId);
        assertThat(createdRow.get("customer_type_code")).isNotNull();
        assertThat(createdRow.get("region_code")).isNull();

        jdbcTemplate.update(
                """
                UPDATE crm_customer
                   SET customer_type_code=NULL, region_code='LOCAL-HZ'
                 WHERE tenant_id=? AND party_id=?
                """,
                tenantId.toString(),
                partyId);

        UUID repairRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult repaired =
                store.importRecord(
                        tenantId,
                        connectorId,
                        repairRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        customer);
        finish(tenantId, connectorId, repairRun, CrmMasterDataObjectType.CUSTOMER, repaired);

        assertThat(repaired.repaired()).isEqualTo(1);
        assertThat(internalCustomerClassification(tenantId, partyId))
                .containsEntry("customer_type_code", createdRow.get("customer_type_code"))
                .containsEntry("region_code", "LOCAL-HZ");
    }

    @Test
    void keepsUnresolvedAddressSourceFieldsAndConfirmsAbsenceOnlyTwice() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        SourceRecord address =
                new SourceRecord(
                        "ADDR-GUID-1",
                        "ADDR-1",
                        "上海仓",
                        "T",
                        null,
                        Instant.parse("2026-08-01T00:30:00Z"),
                        mapOf(
                                "addressId",
                                "ADDR-1",
                                "addressGuid",
                                "ADDR-GUID-1",
                                "clientGuid",
                                "UNKNOWN-CUSTOMER",
                                "clientNum",
                                "C-404",
                                "consignee",
                                "上海仓",
                                "contact",
                                "张三",
                                "phone",
                                "13800000000",
                                "address",
                                "上海市浦东新区",
                                "addressDetail",
                                "世纪大道1号",
                                "isDefault",
                                "T",
                                "futureField",
                                Map.of("provider", "kept")));

        UUID firstRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.ADDRESS);
        ImportResult created =
                store.importRecord(
                        tenantId, connectorId, firstRun, CrmMasterDataObjectType.ADDRESS, address);
        finish(tenantId, connectorId, firstRun, CrmMasterDataObjectType.ADDRESS, created);

        Map<String, Object> binding =
                jdbcTemplate.queryForMap(
                        """
SELECT binding_status, resolution_error_code,
       JSON_UNQUOTE(JSON_EXTRACT(source_fields_json, '$.futureField.provider')) AS future_value
  FROM crm_source_binding
 WHERE tenant_id=? AND connector_id=? AND source_object_type='ADDRESS'
   AND source_object_id='ADDR-GUID-1'
""",
                        CrmUuidCodec.encode(tenantId),
                        CrmUuidCodec.encode(connectorId));
        assertThat(binding)
                .containsEntry("binding_status", "UNRESOLVED")
                .containsEntry("resolution_error_code", "CUSTOMER_NOT_RESOLVED")
                .containsEntry("future_value", "kept");

        UUID absentRun1 = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.ADDRESS);
        finish(
                tenantId,
                connectorId,
                absentRun1,
                CrmMasterDataObjectType.ADDRESS,
                new ImportResult(0, 0, 0, 0, 0, 0));
        assertThat(sourcePresence(tenantId, connectorId)).isEqualTo("ABSENT_CANDIDATE");

        UUID absentRun2 = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.ADDRESS);
        finish(
                tenantId,
                connectorId,
                absentRun2,
                CrmMasterDataObjectType.ADDRESS,
                new ImportResult(0, 0, 0, 0, 0, 0));
        assertThat(sourcePresence(tenantId, connectorId)).isEqualTo("ABSENT");
    }

    @Test
    void batchImportsDuplicateAddressWithPrefetchedProjectionSnapshot() {
        UUID tenantId = UUID.randomUUID();
        UUID connectorId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        UUID customerRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.CUSTOMER);
        ImportResult customer =
                store.importRecord(
                        tenantId,
                        connectorId,
                        customerRun,
                        CrmMasterDataObjectType.CUSTOMER,
                        customerRecord("地址所属客户"));
        finish(tenantId, connectorId, customerRun, CrmMasterDataObjectType.CUSTOMER, customer);

        SourceRecord address = addressRecord("ADDR-GUID-2", "ADDR-2");
        UUID firstRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.ADDRESS);
        ImportResult created =
                store.importRecords(
                                tenantId,
                                connectorId,
                                firstRun,
                                CrmMasterDataObjectType.ADDRESS,
                                List.of(address))
                        .get(0);
        finish(tenantId, connectorId, firstRun, CrmMasterDataObjectType.ADDRESS, created);
        byte[] addressId =
                jdbcTemplate.queryForObject(
                        """
                        SELECT target_id FROM crm_source_binding
                         WHERE tenant_id=? AND connector_id=? AND source_object_type='ADDRESS'
                           AND source_object_id='ADDR-GUID-2'
                        """,
                        byte[].class,
                        CrmUuidCodec.encode(tenantId),
                        CrmUuidCodec.encode(connectorId));

        UUID duplicateRun = start(tenantId, connectorId, actorId, CrmMasterDataObjectType.ADDRESS);
        ImportResult duplicate =
                store.importRecords(
                                tenantId,
                                connectorId,
                                duplicateRun,
                                CrmMasterDataObjectType.ADDRESS,
                                List.of(address))
                        .get(0);
        finish(tenantId, connectorId, duplicateRun, CrmMasterDataObjectType.ADDRESS, duplicate);

        assertThat(created.created()).isEqualTo(1);
        assertThat(duplicate.duplicates()).isEqualTo(1);
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
                                SELECT revision FROM crm_address WHERE tenant_id=? AND id=?
                                """,
                                Long.class,
                                CrmUuidCodec.encode(tenantId),
                                addressId))
                .isZero();
        assertThat(
                        jdbcTemplate.queryForObject(
                                """
SELECT COUNT(*) FROM crm_contact c
  JOIN crm_address a ON a.tenant_id=c.tenant_id AND a.contact_id=c.id
 WHERE a.tenant_id=? AND a.id=?
""",
                                Integer.class,
                                CrmUuidCodec.encode(tenantId),
                                addressId))
                .isEqualTo(1);
    }

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.rigour.tenant.iam.client.SupplyAuthorizationClient authorizations;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.rigour.merchant.application.port.out.CrmEmployeeClient employeeClient;

    @Test
    void currentCustomerScopeUsesPrimaryOwnerAndRegionBeforePaging() {
        UUID tenant = UUID.randomUUID(), user = UUID.randomUUID();
        String tenantKey = tenant.toString();
        area(tenant, "HZ", null);
        area(tenant, "HZ_CHILD", "HZ");
        area(tenant, "NB", null);
        org.mockito.Mockito.when(
                        employeeClient.owner(
                                org.mockito.ArgumentMatchers.eq(tenantKey),
                                org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(
                        invocation ->
                                new com.rigour.merchant.application.port.out.CrmEmployeeClient
                                        .Owner(invocation.getArgument(1), "HR员工", true, null, 1));
        org.mockito.Mockito.when(assignmentTargets.byEmployee(org.mockito.ArgumentMatchers.eq(tenantKey),org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> new com.rigour.tenant.iam.api.v1.model.CustomerAssignmentTargetView(
                    tenant,null,invocation.getArgument(1),"HR员工",null,true,null,0,
                    new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("ALL",List.of())));
        internalCustomerStore.create(
                tenantKey, "C-A", customer("杭州一", "HZ", "EMP-A", 0), user.toString());
        internalCustomerStore.create(
                tenantKey, "C-B", customer("杭州二", "HZ_CHILD", "EMP-B", 0), user.toString());
        internalCustomerStore.create(
                tenantKey, "C-C", customer("杭州待分配", "HZ", null, 0), user.toString());
        var hidden =
                internalCustomerStore.create(
                        tenantKey, "C-D", customer("宁波一", "NB", "EMP-A", 0), user.toString());
        java.util.Map<Long, UUID> parties = new java.util.HashMap<>();
        for (Long id :
                jdbcTemplate.queryForList(
                        "SELECT id FROM crm_customer WHERE tenant_id=?", Long.class, tenantKey))
            parties.put(id, linkDirectory(tenant, id));
        var caller =
                new com.rigour.shared.context.CallerIdentity(
                        "TENANT",
                        user,
                        tenant,
                        user,
                        null,
                        UUID.randomUUID(),
                        0,
                        0,
                        0,
                        java.util.Set.of("TENANT_SUPER_ADMIN"),
                        java.util.Set.of("*:*:*"));
        org.mockito.Mockito.when(authorizations.authorization(caller, "crm:customer:read"))
                .thenReturn(customerPolicy(caller, "SELF"));
        var criteria =
                new com.rigour.merchant.application.port.out.CrmInternalCustomerStore
                        .CustomerSearchCriteria(null, null, null, null, null, null, null, null);
        com.rigour.shared.context.TestAuthorizationContext.set(caller);
        try {
            assertThat(internalCustomerStore.customers(tenantKey, 0, 1, criteria).total())
                    .isEqualTo(1);
            assertThat(internalCustomerStore.customer(tenantKey, hidden.id())).isEmpty();
            assertThat(queryStore.customers(tenant, 0, 1, null, null).total()).isEqualTo(1);
            var displayed=queryStore.customers(tenant,0,1,null,null).items().getFirst();
            assertThat(displayed.areaName()).isEqualTo("HZ");
            assertThat(displayed.salesAssignments()).filteredOn(a->"PRIMARY".equals(a.assignmentType())).extracting(com.rigour.merchant.api.v1.model.SalesAssignmentView::employeeCode).containsExactly("EMP-A");
            assertThat(queryStore.customer(tenant,displayed.id()).salesAssignments()).filteredOn(a->"PRIMARY".equals(a.assignmentType())).extracting(com.rigour.merchant.api.v1.model.SalesAssignmentView::employeeCode).containsExactly("EMP-A");
            assertThat(queryStore.shippingAddresses(tenant, 0, 1, null).total()).isEqualTo(1);
            assertThatThrownBy(() -> queryStore.customer(tenant, parties.get(hidden.id())))
                    .hasMessageContaining("不存在");
            org.mockito.Mockito.when(authorizations.authorization(caller, "crm:customer:read"))
                    .thenReturn(customerPolicy(caller, "REGION"));
            var city = internalCustomerStore.customers(tenantKey, 0, 1, criteria);
            assertThat(city.total()).isEqualTo(3);
            assertThat(city.items()).hasSize(1);
            assertThat(queryStore.customers(tenant, 0, 1, null, null).total()).isEqualTo(3);
            assertThat(queryStore.shippingAddresses(tenant, 0, 1, null).total()).isEqualTo(3);
            // 部门范围用 HR 主责员工集合过滤，且不能越过用户 HZ 地区上限。
            var base = customerPolicy(caller, "ALL");
            var all = new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("ALL", List.of());
            var department = new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("SPECIFIED", List.of("10"));
            var rule = new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Clause(UUID.randomUUID(), "CUSTOMER", "DEPARTMENT", department, all, all, false);
            var deptPolicy = new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView(base.mode(), base.tenantId(), base.userId(), base.employeeCode(),
                    base.applicationVersion(), base.memberVersion(), base.employeeRevision(), base.organizationVersion(), base.permissions(), base.action(), true,
                    List.of(rule), base.regionLimit(), base.warehouseLimit());
            org.mockito.Mockito.when(employeeClient.departmentMembers(tenantKey, List.of("10"), false)).thenReturn(List.of("EMP-A"));
            org.mockito.Mockito.when(authorizations.authorization(caller, "crm:customer:read")).thenReturn(deptPolicy);
            assertThat(internalCustomerStore.customers(tenantKey, 0, 1, criteria).total()).isEqualTo(1);
            assertThat(queryStore.customers(tenant, 0, 1, null, null).total()).isEqualTo(1);
            assertThat(internalCustomerStore.customer(tenantKey, hidden.id())).isEmpty();
            org.mockito.Mockito.when(employeeClient.departmentMembers(tenantKey, List.of("10"), false)).thenReturn(List.of());
            assertThat(internalCustomerStore.customers(tenantKey, 0, 1, criteria).total()).isZero();
            org.mockito.Mockito.when(employeeClient.departmentMembers(tenantKey, List.of("10"), false)).thenThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "HR unavailable"));
            assertThatThrownBy(() -> internalCustomerStore.customers(tenantKey, 0, 1, criteria)).hasMessageContaining("HR unavailable");

        } finally {
            com.rigour.shared.context.TestAuthorizationContext.clear();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.rigour.merchant.application.port.out.CustomerResponsibilityStore responsibilityStore;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.rigour.merchant.application.port.out.CustomerAssignmentTargetClient assignmentTargets;

    @Test
    void locallyTransferredOwnerSurvivesExternalSyncAndRecordsConflict() {
        UUID tenant = UUID.randomUUID(), user = UUID.randomUUID();
        String tenantKey = tenant.toString();
        Instant time = Instant.parse("2026-08-01T00:00:00Z");
        var source =
                new ExternalCrmCustomerRowCommand(
                        null,
                        "TEST_SOURCE",
                        "SOURCE-1",
                        "SOURCE-1",
                        "历史客户",
                        null,
                        null,
                        "测试来源",
                        null,
                        null,
                        "杭州",
                        null,
                        "EMP-OLD",
                        "旧员工",
                        null,
                        "营业",
                        time,
                        time,
                        "source-hash-1",
                        "{}");
        var sync =
                internalCustomerStore.syncExternalCustomers(
                        tenantKey,
                        "FEISHU",
                        List.of(source),
                        user.toString(),
                        new BusinessCodeGenerator());
        assertThat(sync.created()).isEqualTo(1);
        long id =
                jdbcTemplate.queryForObject(
                        "SELECT id FROM crm_customer WHERE tenant_id=?", Long.class, tenantKey);
        var old = internalCustomerStore.customer(tenantKey, id).orElseThrow();
        org.mockito.Mockito.when(employeeClient.owner(tenantKey, "EMP-NEW"))
                .thenReturn(
                        new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                                "EMP-NEW", "HR真实姓名", true, null, 1));
        org.mockito.Mockito.when(assignmentTargets.byEmployee(tenantKey,"EMP-NEW"))
                .thenReturn(new com.rigour.tenant.iam.api.v1.model.CustomerAssignmentTargetView(
                    tenant,null,"EMP-NEW","HR真实姓名",null,true,null,0,
                    new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("ALL",List.of())));
        var changed =
                responsibilityStore.transfer(
                        tenantKey,
                        id,
                        new com.rigour.merchant.api.v1.CustomerResponsibilityApi.Change(
                                "EMP-NEW", old.regionCode(), old.revision(), "城市业务移交"),
                        user.toString());
        assertThat(changed.employeeName()).isEqualTo("HR真实姓名");
        internalCustomerStore.syncExternalCustomers(
                tenantKey, "FEISHU", List.of(source), user.toString(), new BusinessCodeGenerator());
        assertThat(internalCustomerStore.customer(tenantKey, id).orElseThrow().ownerEmployeeCode())
                .isEqualTo("EMP-NEW");
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM crm_customer_responsibility_history WHERE"
                                    + " tenant_id=? AND customer_id=?",
                                Integer.class,
                                tenantKey,
                                id))
                .isEqualTo(2);
        assertThat(
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM crm_responsibility_source_conflict WHERE"
                                    + " tenant_id=? AND customer_id=? AND status='PENDING'",
                                Integer.class,
                                tenantKey,
                                id))
                .isEqualTo(1);
        assertThatThrownBy(
                        () ->
                                responsibilityStore.transfer(
                                        tenantKey,
                                        id,
                                        new com.rigour.merchant.api.v1.CustomerResponsibilityApi
                                                .Change(
                                                "EMP-NEW",
                                                old.regionCode(),
                                                old.revision(),
                                                "过期移交"),
                                        user.toString()))
                .hasMessageContaining("修改");
        var overview = responsibilityStore.overview(tenantKey, id);
        long pending = overview.conflicts().getFirst().id();
        var kept =
                responsibilityStore.resolve(
                        tenantKey,
                        id,
                        pending,
                        new com.rigour.merchant.api.v1.CustomerResponsibilityApi.Resolution(
                                "KEEP_LOCAL", overview.revision(), "保留本次人工移交"),
                        user.toString());
        assertThat(kept.pendingCount()).isZero();
        internalCustomerStore.syncExternalCustomers(
                tenantKey, "FEISHU", List.of(source), user.toString(), new BusinessCodeGenerator());
        assertThat(responsibilityStore.overview(tenantKey, id).pendingCount()).isZero();
        var current = internalCustomerStore.customer(tenantKey, id).orElseThrow();
        assertThatThrownBy(
                        () ->
                                internalCustomerStore.update(
                                        tenantKey,
                                        id,
                                        customer(
                                                current.customerName(),
                                                current.regionCode(),
                                                "EMP-OTHER",
                                                current.revision()),
                                        user.toString()))
                .hasMessageContaining("客户归属管理");
    }

    private UUID linkDirectory(UUID tenant, long customer) {
        UUID party = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO"
                    + " crm_party(id,tenant_id,party_code,display_name,created_time,updated_time)"
                    + " VALUES(?,?,?,'目录客户',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                CrmUuidCodec.encode(party),
                CrmUuidCodec.encode(tenant),
                "DIR-" + customer);
        jdbcTemplate.update(
                "INSERT INTO crm_customer_profile(party_id,tenant_id,created_time,updated_time)"
                    + " VALUES(?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                CrmUuidCodec.encode(party),
                CrmUuidCodec.encode(tenant));
        jdbcTemplate.update(
                "INSERT INTO"
                    + " crm_address(id,tenant_id,party_id,address_type,created_time,updated_time)"
                    + " VALUES(?,?,?,'SHIPPING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                CrmUuidCodec.encode(UUID.randomUUID()),
                CrmUuidCodec.encode(tenant),
                CrmUuidCodec.encode(party));
        jdbcTemplate.update(
                "UPDATE crm_customer SET party_id=? WHERE tenant_id=? AND id=?",
                CrmUuidCodec.encode(party),
                tenant.toString(),
                customer);
        return party;
    }

    private static com.rigour.merchant.api.v1.model.InternalCustomerCommand customer(
            String name, String region, String employee, int revision) {
        return new com.rigour.merchant.api.v1.model.InternalCustomerCommand(
                name,
                null,
                null,
                null,
                region,
                null,
                null,
                employee,
                "客户端不可信姓名",
                null,
                null,
                "ACTIVE",
                null,
                revision);
    }

    private void area(UUID tenant, String code, String parent) {
        jdbcTemplate.update(
                "INSERT INTO"
                    + " crm_customer_area(id,tenant_id,area_code,area_name,parent_area_code,status,created_time,updated_time)"
                    + " VALUES(?,?,?,?,?,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                CrmUuidCodec.encode(UUID.randomUUID()),
                CrmUuidCodec.encode(tenant),
                code,
                code,
                parent);
    }

    private static com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView customerPolicy(
            com.rigour.shared.context.CallerIdentity c, String mode) {
        var none =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit(
                        "NONE", List.of());
        var region =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit(
                        "SPECIFIED", List.of("HZ"));
        var clause =
                new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Clause(
                        UUID.randomUUID(), "CUSTOMER", mode, none, region, none, true);
        return new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView(
                "ACTIVE",
                c.tenantId(),
                c.userId(),
                "EMP-A",
                1,
                1,
                1,
                1,
                java.util.Set.of("crm:customer:read"),
                "crm:customer:read",
                true,
                List.of(clause),
                region,
                none);
    }

    @Test
    void businessCreationPreservesFeishuFactsAcrossDhbUpdatesAndCursorNeverRewinds() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var type = CrmMasterDataObjectType.CUSTOMER;
        UUID run = start(tenant, connector, actor, type);
        var original = customerRecord("历史客户");
        var imported = store.importRecord(tenant, connector, run, type, original);
        finish(tenant, connector, run, type, imported);
        var row = jdbcTemplate.queryForMap("SELECT business_created_at, created_time, business_created_by_name FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(row.get("business_created_at").toString()).startsWith("2026-07-01");
        assertThat(row.get("business_created_by_name")).isNull(); // Inviter/业务员都不是创建人
        jdbcTemplate.update("UPDATE crm_customer SET business_created_at='2026-06-01 01:02:03', business_created_by_id='ou-original', business_created_by_name='原创建人', business_creation_source='FEISHU' WHERE tenant_id=?", tenant.toString());
        run = start(tenant, connector, actor, type);
        imported = store.importRecord(tenant, connector, run, type, customerRecord("历史客户改名"));
        var watermark = Instant.parse("2026-09-15T16:00:00Z");
        store.completeCustomerWindow(tenant, connector, run, new RunStatistics(1,0,1,0,0,0,0,1), watermark);
        row = jdbcTemplate.queryForMap("SELECT business_created_at, business_created_by_name, business_creation_source FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(row.get("business_created_at").toString()).startsWith("2026-06-01T01:02:03");
        assertThat(row.get("business_created_by_name")).isEqualTo("原创建人");
        assertThat(row.get("business_creation_source")).isEqualTo("FEISHU");
        assertThat(store.customerSyncCursor(tenant, connector)).isEqualTo(watermark);
        jdbcTemplate.update("UPDATE crm_customer SET source_system_code='FEISHU', source_tenant_key='FEISHU_STORE', source_customer_id='SP-ORIGINAL' WHERE tenant_id=?", tenant.toString());
        var replay = new ExternalCrmCustomerRowCommand(null, "FEISHU_STORE", "SP-ORIGINAL", "SP-ORIGINAL",
                "过期的订单门店名称", null, null, null, null, null, null, null, null, "旧业务员", null, "营业",
                Instant.parse("2026-08-25T00:00:00Z"), Instant.parse("2026-08-25T00:00:00Z"), "old-order-hash", "{}");
        var replayed = internalCustomerStore.syncExternalCustomers(tenant.toString(), "FEISHU", List.of(replay), actor.toString(), new BusinessCodeGenerator());
        assertThat(replayed.unchanged()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT customer_name FROM crm_customer WHERE tenant_id=?", String.class, tenant.toString())).isEqualTo("历史客户改名");
        run = start(tenant, connector, actor, type);
        store.completeCustomerWindow(tenant, connector, run, new RunStatistics(0,0,0,0,0,0,0,1), watermark.minusSeconds(60));
        assertThat(store.customerSyncCursor(tenant, connector)).isEqualTo(watermark);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?", Integer.class, tenant.toString())).isEqualTo(1);
    }

    @Test
    void mergedCustomerAliasCannotOverwriteChosenOwnerOrOriginalCreation() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var type = CrmMasterDataObjectType.CUSTOMER;
        UUID run = start(tenant, connector, actor, type);
        var primaryRecord = customerRecord("已确认主客户");
        finish(tenant, connector, run, type, store.importRecord(tenant, connector, run, type, primaryRecord));
        byte[] party = customerTargetId(tenant, connector);
        jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code='EMP-CHOSEN', owner_employee_name_snapshot='曹健', business_created_at='2026-06-01 01:02:03', business_created_by_name='飞书创建人', business_creation_source='FEISHU' WHERE tenant_id=?", tenant.toString());
        jdbcTemplate.update("INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,target_type,target_id,binding_status,primary_customer_source_id,source_fields_json,source_payload_hash,synced_at,created_time,updated_time) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER','SECONDARY','PARTY',?,'UNRESOLVED','CLIENT-GUID-1',JSON_OBJECT(),REPEAT('0',64),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", UUID.randomUUID().toString(), tenant.toString(), connector.toString(), party);
        Map<String,Object> fields = new LinkedHashMap<>(primaryRecord.sourceFields());
        fields.put("clientGUID", "SECONDARY");
        fields.put("clientNO", "C-SECONDARY");
        fields.put("clientCompanyName", "不能覆盖主客户名称");
        fields.put("staffID", "OTHER-STAFF"); // Deliberately unmapped: secondary ownership is not authoritative.
        fields.put("staffName", "李苏阳");
        var secondary = new SourceRecord("SECONDARY", "C-SECONDARY", "不能覆盖主客户名称", "T",
                Instant.parse("2026-08-25T00:00:00Z"), Instant.parse("2026-09-16T00:00:00Z"), fields);
        run = start(tenant, connector, actor, type);
        assertThat(store.importRecord(tenant, connector, run, type, secondary).repaired()).isEqualTo(1);
        assertThat(store.importRecord(tenant, connector, run, type, secondary).duplicates()).isEqualTo(1);
        var row = jdbcTemplate.queryForMap("SELECT customer_name, owner_employee_code, business_created_at, business_created_by_name FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(row.get("customer_name")).isEqualTo("已确认主客户");
        assertThat(row.get("owner_employee_code")).isEqualTo("EMP-CHOSEN");
        assertThat(row.get("business_created_at").toString()).startsWith("2026-06-01T01:02:03");
        assertThat(row.get("business_created_by_name")).isEqualTo("飞书创建人");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?", Integer.class, tenant.toString())).isEqualTo(1);
        long customerId = jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?", Long.class, tenant.toString());
        jdbcTemplate.update("INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,target_type,target_id,binding_status,primary_customer_source_id,source_fields_json,source_payload_hash,synced_at,created_time,updated_time) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER','THIRD','PARTY',?,'UNRESOLVED','CLIENT-GUID-1',JSON_OBJECT(),REPEAT('0',64),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", UUID.randomUUID().toString(), tenant.toString(), connector.toString(), party);
        var thirdFields = new LinkedHashMap<String,Object>(fields);
        thirdFields.put("clientGUID", "THIRD"); thirdFields.put("clientNO", "C-THIRD");
        var third = new SourceRecord("THIRD", "C-THIRD", "已确认主客户", "T", secondary.sourceCreatedAt(), secondary.sourceUpdatedAt(), thirdFields);
        assertThat(store.importRecord(tenant, connector, run, type, third).repaired()).isEqualTo(1);
        assertThat(internalCustomerStore.customer(tenant.toString(), customerId).orElseThrow().dhbLinked()).isTrue();
        var aliasFilter = new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,null,null,null,null,null,null,null,null,null,null,"LINKED");
        var matches = internalCustomerStore.customers(tenant.toString(),0,1,aliasFilter);
        assertThat(matches.total()).isEqualTo(1);
        assertThat(matches.items().getFirst().id()).isEqualTo(customerId);
        assertThat(matches.items().getFirst().dhbLinked()).isTrue();
        assertThat(internalCustomerStore.customers(UUID.randomUUID().toString(),0,10,aliasFilter).total()).isZero();
        var mappings = store.externalObjectMappings(tenant, connector, run, type);
        assertThat(mappings).hasSize(3);
        assertThat(mappings).extracting(m -> m.sourceObjectNo()).containsExactlyInAnyOrder("C-001", "C-SECONDARY", "C-THIRD");
        assertThat(mappings).allSatisfy(m -> assertThat(m.internalObjectId()).isEqualTo(customerId));
        jdbcTemplate.update("UPDATE crm_source_binding SET primary_customer_source_id='MISSING' WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECONDARY'", tenant.toString());
        assertThat(store.importRecord(tenant, connector, run, type, secondary).unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT target_id FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECONDARY'", byte[].class, tenant.toString())).isEqualTo(party);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?", Integer.class, tenant.toString())).isEqualTo(1);
        store.completeRun(tenant, connector, run, type, new RunStatistics(3,0,0,1,1,0,0,1), false);
    }

    @Test
    void customerSyncStillRequiresEmployeeAndPreservesLocalRegionWhenAreaIsUnmapped() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var type = CrmMasterDataObjectType.CUSTOMER;
        UUID run = start(tenant, connector, actor, type);
        var good = customerRecordWithTypeArea("TYPE-1", "UNKNOWN");
        var fields = new LinkedHashMap<String,Object>(good.sourceFields());
        fields.put("_employeeBySourceId", Map.of());
        var unresolvedEmployee = new SourceRecord(good.sourceId(), good.sourceCode(), good.sourceName(), good.sourceStatus(), good.sourceCreatedAt(), good.sourceUpdatedAt(), fields);
        assertThat(store.importRecord(tenant, connector, run, type, unresolvedEmployee).unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?", Integer.class, tenant.toString())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_party WHERE tenant_id=UUID_TO_BIN(?)", Integer.class, tenant.toString())).isZero();
        assertThat(store.importRecord(tenant, connector, run, type, good).created()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?",
                String.class, tenant.toString())).isNull();
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("CONFLICT"));
        queryStore.createCustomerArea(tenant, "LOCAL-NJ",
                new CrmCustomerAreaCommand("南京", null, "ACTIVE", 0, 1), actor);
        jdbcTemplate.update("UPDATE crm_customer SET region_code='LOCAL-NJ' WHERE tenant_id=?", tenant.toString());
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
        var before = jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?", tenant.toString());
        assertThat(before.get("owner_employee_code")).isEqualTo("EMP-PRIMARY");
        assertThat(before.get("owner_employee_name_snapshot")).isEqualTo("本系统员工");
        // Same source payload, but HR no longer resolves it: cannot take the duplicate fast path.
        assertThat(store.importRecord(tenant, connector, run, type, unresolvedEmployee).unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?", tenant.toString())).usingRecursiveComparison().isEqualTo(before);
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("CONFLICT"));
        assertThat(store.pendingCustomerRecords(tenant, connector)).hasSize(1);
        // The same source version recovers after HR association is repaired; historical creation stays intact.
        assertThat(store.importRecord(tenant, connector, run, type, good).unmapped()).isZero();
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
        assertThat(store.pendingCustomerRecords(tenant, connector)).isEmpty();
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?", tenant.toString()).get("business_created_at"))
                .isEqualTo(before.get("business_created_at"));
        for (String areaId : List.of("UNKNOWN-AREA", "")) {
            fields = new LinkedHashMap<>(good.sourceFields());
            fields.put("clientArea", areaId);
            var changedArea = new SourceRecord(good.sourceId(), good.sourceCode(), good.sourceName(),
                    good.sourceStatus(), good.sourceCreatedAt(), good.sourceUpdatedAt(), fields);
            assertThat(store.importRecord(tenant, connector, run, type, changedArea).unmapped()).isZero();
            assertThat(jdbcTemplate.queryForObject("SELECT region_code FROM crm_customer WHERE tenant_id=?",
                    String.class, tenant.toString())).isEqualTo("LOCAL-NJ");
        }
        store.completeRun(tenant, connector, run, type, new RunStatistics(6,0,0,1,0,0,0,1), false);
    }

    @Test
    void legacyResolvedCustomerWithoutOwnerIsRetriedAndCannotKeepAnActiveOrderMapping() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;
        var run=start(tenant,connector,actor,type);
        var record=customerRecord("旧规则漏检客户");
        assertThat(store.importRecord(tenant,connector,run,type,record).created()).isEqualTo(1);
        jdbcTemplate.update("UPDATE crm_customer SET region_code='DEFAULT-AREA' WHERE tenant_id=?", tenant.toString());
        jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code=NULL,owner_employee_name_snapshot=NULL WHERE tenant_id=?",tenant.toString());
        assertThat(store.pendingCustomerRecords(tenant,connector)).hasSize(1);
        assertThat(store.externalObjectMappings(tenant,connector,run,type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("CONFLICT"));
        assertThat(store.importRecords(tenant,connector,run,type,List.of(record)).getFirst().repaired()).isEqualTo(1);
        assertThat(store.pendingCustomerRecords(tenant,connector)).isEmpty();
        assertThat(store.externalObjectMappings(tenant,connector,run,type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
        finish(tenant,connector,run,type,CrmMasterDataStore.ImportResult.repairedOne());
    }

    @Test
    void syncMatchesOnlyUniqueSameOwnerNameAndPreservesHistoricalCreation() {
        for (String scenario : List.of("different-city", "unique", "multiple", "account-conflict")) {
            UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
            var run=start(tenant,connector,actor,CrmMasterDataObjectType.CUSTOMER);
            String city="different-city".equals(scenario)?"南京地区":"上海地区";
            queryStore.createCustomerArea(tenant,"LEGACY-CITY",new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand(city,null,"ACTIVE",0,1),actor);
            for (int i=0;i<("multiple".equals(scenario)?2:1);i++)
                jdbcTemplate.update("INSERT INTO crm_customer(tenant_id,customer_code,customer_name,region_code,source_system_code,status_code,revision,created_time,updated_time,business_created_at,business_created_by_name,owner_management_mode,owner_employee_code) VALUES(?,?,?,?, 'FEISHU','ACTIVE',0,'2026-04-01 01:02:03','2026-04-01 01:02:03','2026-04-01 01:02:03','历史创建人','LOCAL','OLD-OWNER')",tenant.toString(),"LEGACY-"+i,"同城匹配门店","LEGACY-CITY");
            if (!"different-city".equals(scenario)) jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code='EMP-PRIMARY' WHERE tenant_id=?",tenant.toString());
            if ("account-conflict".equals(scenario))
                jdbcTemplate.update("INSERT INTO crm_customer(tenant_id,customer_code,customer_name,login_account,status_code,revision,created_time,updated_time) VALUES(?,'OTHER','其他客户','customer001','ACTIVE',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",tenant.toString());
            var typeRun=start(tenant,connector,actor,CrmMasterDataObjectType.CUSTOMER_TYPE);
            var typeResult=store.importRecord(tenant,connector,typeRun,CrmMasterDataObjectType.CUSTOMER_TYPE,
                    new SourceRecord("TYPE-1","TYPE-1","批发客户","T",null,null,mapOf("typeName","批发客户")));
            finish(tenant,connector,typeRun,CrmMasterDataObjectType.CUSTOMER_TYPE,typeResult);
            var original=customerRecord("同城匹配门店");
            var fields=new LinkedHashMap<String,Object>(original.sourceFields());fields.put("clientType","TYPE-1");
            var source=new SourceRecord(original.sourceId(),original.sourceCode(),original.sourceName(),original.sourceStatus(),original.sourceCreatedAt(),original.sourceUpdatedAt(),fields);
            var before=jdbcTemplate.queryForMap("SELECT id,created_time,business_created_at,business_created_by_name,source_system_code FROM crm_customer WHERE tenant_id=? AND customer_code='LEGACY-0'",tenant.toString());
            var result=store.importRecord(tenant,connector,run,CrmMasterDataObjectType.CUSTOMER,source);
            if ("different-city".equals(scenario)) {
                assertThat(result.created()).isEqualTo(1);
            } else if ("unique".equals(scenario)) {
                assertThat(result.repaired()).isEqualTo(1);
                assertThat(store.pendingCustomerRecords(tenant,connector)).isEmpty();
                assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?",Integer.class,tenant.toString())).isEqualTo(1);
                var current=jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?",tenant.toString());
                assertThat(current.get("login_account")).isEqualTo("customer001");
                assertThat(current.get("owner_employee_code")).isNotEqualTo("OLD-OWNER").isNotNull();
                assertThat(current.get("customer_type_code")).isNotNull();
                assertThat(current.get("settlement_type_code")).isEqualTo("prepaid");
                assertThat(store.importRecord(tenant,connector,run,CrmMasterDataObjectType.CUSTOMER,source).duplicates()).isEqualTo(1);
            } else {
                assertThat(result.unmapped()).isEqualTo(1);
                assertThat(store.pendingCustomerRecords(tenant,connector)).hasSize(1);
                assertThat(jdbcTemplate.queryForObject("SELECT login_account FROM crm_customer WHERE tenant_id=? AND customer_code='LEGACY-0'",String.class,tenant.toString())).isNull();
            }
            assertThat(jdbcTemplate.queryForMap("SELECT id,created_time,business_created_at,business_created_by_name,source_system_code FROM crm_customer WHERE tenant_id=? AND customer_code='LEGACY-0'",tenant.toString())).isEqualTo(before);
            finish(tenant,connector,run,CrmMasterDataObjectType.CUSTOMER,result);
        }
    }

    @Test
    void customerProfileSyncExposesAccountAndBindingWithoutChangingCreation() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;UUID run=start(tenant,connector,actor,type);
        var record=customerRecord("账号同步客户");
        finish(tenant,connector,run,type,store.importRecord(tenant,connector,run,type,record));
        var row=jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?",tenant.toString());
        assertThat(row.get("login_account")).isEqualTo("customer001");
        assertThat(row).doesNotContainKey("dhb_customer_code");
        assertThat(row.get("settlement_type_code")).isEqualTo("prepaid");
        assertThat(row.get("synced_by")).isEqualTo(actor.toString());
        Object creation=row.get("business_created_at"), modified=row.get("updated_time");
        UUID nextActor=UUID.randomUUID();run=start(tenant,connector,nextActor,type);
        var result=store.importRecord(tenant,connector,run,type,record);
        assertThat(result.duplicates()).isEqualTo(1);
        finish(tenant,connector,run,type,result);
        var next=jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?",tenant.toString());
        assertThat(next.get("synced_by")).isEqualTo(nextActor.toString());
        assertThat(next.get("business_created_at")).isEqualTo(creation);
        assertThat(next.get("updated_time")).isEqualTo(modified);
        var view=internalCustomerStore.customer(tenant.toString(),((Number)row.get("id")).longValue()).orElseThrow();
        assertThat(view.loginAccount()).isEqualTo("customer001");assertThat(view.dhbLinked()).isTrue();assertThat(view.syncedAt()).isNotNull();
    }

    @Test
    void externalAddressSyncKeepsLocallySelectedDefault() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;UUID run=start(tenant,connector,actor,type);
        finish(tenant,connector,run,type,store.importRecord(tenant,connector,run,type,customerRecord("地址同步客户")));
        long customer=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        shippingStore.save(tenant.toString(),customer,null,new com.rigour.merchant.api.v1.model.CustomerShippingAddressCommand(null,"本地收货人","13800000001","浙江省杭州市","本地详细地址",true,null),actor.toString());
        type=CrmMasterDataObjectType.ADDRESS;run=start(tenant,connector,actor,type);
        finish(tenant,connector,run,type,store.importRecord(tenant,connector,run,type,addressRecord("NEW-SHIPPING", "N-1")));
        var addresses=shippingStore.addresses(tenant.toString(),customer);
        assertThat(addresses).hasSize(2);
        assertThat(addresses.stream().filter(com.rigour.merchant.api.v1.model.CustomerShippingAddressView::defaultAddress).count()).isEqualTo(1);
        assertThat(internalCustomerStore.customer(tenant.toString(),customer).orElseThrow().contactName()).isEqualTo("本地收货人");
    }

    @Test
    void mergedCustomerAddressesRetainBothSourcesButOnlyPrimaryDefault() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; UUID run=start(tenant,connector,actor,type);
        var primary=customerRecord("合并地址客户");
        finish(tenant,connector,run,type,store.importRecord(tenant,connector,run,type,primary));
        byte[] party=customerTargetId(tenant,connector);
        jdbcTemplate.update("INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,target_type,target_id,binding_status,primary_customer_source_id,source_fields_json,source_payload_hash,synced_at,created_time,updated_time) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER','SECONDARY','PARTY',?,'UNRESOLVED','CLIENT-GUID-1',JSON_OBJECT(),REPEAT('0',64),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),tenant.toString(),connector.toString(),party);
        var fields=new LinkedHashMap<String,Object>(primary.sourceFields());
        fields.put("clientGUID","SECONDARY"); fields.put("clientNO","C-SECONDARY");
        run=start(tenant,connector,actor,type);
        finish(tenant,connector,run,type,store.importRecord(tenant,connector,run,type,new SourceRecord("SECONDARY","C-SECONDARY","合并地址客户","T",primary.sourceCreatedAt(),primary.sourceUpdatedAt(),fields)));
        type=CrmMasterDataObjectType.ADDRESS; run=start(tenant,connector,actor,type);
        var mainAddress=addressRecord("MAIN-ADDRESS","MAIN-A");
        var secondaryFields=new LinkedHashMap<String,Object>(mainAddress.sourceFields());
        secondaryFields.put("clientGuid","SECONDARY"); secondaryFields.put("clientNum","C-SECONDARY");
        var secondaryAddress=new SourceRecord("SECONDARY-ADDRESS","SECONDARY-A","副地址","T",null,mainAddress.sourceUpdatedAt(),secondaryFields);
        store.importRecord(tenant,connector,run,type,secondaryAddress);
        store.importRecord(tenant,connector,run,type,mainAddress);
        // Repair an already-imported duplicate default even when the source payload is unchanged.
        jdbcTemplate.update("UPDATE crm_address SET is_default=1 WHERE tenant_id=UUID_TO_BIN(?) AND address_type='SHIPPING'",tenant.toString());
        assertThat(store.importRecord(tenant,connector,run,type,secondaryAddress).duplicates()).isEqualTo(1);
        long customer=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        var addresses=shippingStore.addresses(tenant.toString(),customer);
        assertThat(addresses).hasSize(2);
        assertThat(addresses.stream().filter(com.rigour.merchant.api.v1.model.CustomerShippingAddressView::defaultAddress).count()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT a.is_default FROM crm_address a JOIN crm_source_binding b ON b.target_id=a.id AND b.tenant_id=a.tenant_id WHERE b.tenant_id=UUID_TO_BIN(?) AND b.source_object_id='MAIN-ADDRESS'",Boolean.class,tenant.toString())).isTrue();
        store.completeRun(tenant,connector,run,type,new RunStatistics(3,2,0,0,1,0,0,1),false);
    }

    @Test
    void customerTimeSortingAppliesBeforePagination() {
        String tenant=UUID.randomUUID().toString(),actor=UUID.randomUUID().toString();
        for (int i=1;i<=3;i++) {
            var command=new com.rigour.merchant.api.v1.model.InternalCustomerCommand("排序客户"+i,null,null,null,null,null,null,null,null,"postpaid",null,"ACTIVE",null,null,"sort-"+i);
            var created=internalCustomerStore.create(tenant,"SORT-"+i,command,actor);
            jdbcTemplate.update("UPDATE crm_customer SET business_created_at=?,synced_at=?,updated_time=? WHERE id=? AND tenant_id=?","2026-09-0"+i+" 00:00:00","2026-09-0"+(4-i)+" 00:00:00","2026-09-01 00:00:00",created.id(),tenant);
        }
        var defaults=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,null,null,null,null);
        assertThat(internalCustomerStore.customers(tenant,0,1,defaults).items().getFirst().customerName()).isEqualTo("排序客户3");
        var synced=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,null,null,null,null,"syncedAt","desc");
        assertThat(internalCustomerStore.customers(tenant,0,1,synced).items().getFirst().customerName()).isEqualTo("排序客户1");
        assertThat(internalCustomerStore.customers(tenant,1,1,synced).items().getFirst().customerName()).isEqualTo("排序客户2");
        var ascending=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,null,null,null,null,"businessCreatedAt","asc");
        assertThat(internalCustomerStore.customers(tenant,0,1,ascending).items().getFirst().customerName()).isEqualTo("排序客户1");
    }

    private com.rigour.merchant.api.v1.model.InternalCustomerCommand identityCommand(String name, String region, String account, Integer revision) {
        return new com.rigour.merchant.api.v1.model.InternalCustomerCommand(name,null,null,null,region,null,null,null,null,"postpaid",null,"ACTIVE",null,revision,account);
    }

    @Test
    void customerIdentityProtectsCityAndAccountsWithoutBlockingLegacyMaintenance() {
        UUID t=UUID.randomUUID(), a=UUID.randomUUID(); String tenant=t.toString(), actor=a.toString();
        for (String[] area : List.of(new String[]{"HZ","杭州"},new String[]{"HZ2","杭州市"},new String[]{"NB","宁波地区"}))
            queryStore.createCustomerArea(t,area[0],new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand(area[1],null,"ACTIVE",0,1),a);
        var original=internalCustomerStore.create(tenant,"ONE",identityCommand("同城门店","HZ","Login-One",null),actor);
        assertThatThrownBy(() -> internalCustomerStore.create(tenant,"TWO",identityCommand(" 同城门店 ","HZ2","different",null),actor)).hasMessageContaining("同一城市");
        var other=internalCustomerStore.create(tenant,"OTHER",identityCommand("同城门店","NB","login-two",null),actor);
        assertThatThrownBy(() -> internalCustomerStore.create(tenant,"THREE",identityCommand("另一门店","NB"," login-one ",null),actor)).hasMessageContaining("客户账号");
        assertThatThrownBy(() -> internalCustomerStore.update(tenant,other.id(),identityCommand("同城门店","NB","LOGIN-ONE",other.revision()),actor)).hasMessageContaining("客户账号");
        var legacy=internalCustomerStore.create(tenant,"LEGACY",identityCommand("历史旧名","HZ2","legacy",null),actor);
        jdbcTemplate.update("UPDATE crm_customer SET customer_name='同城门店' WHERE id=? AND tenant_id=?",legacy.id(),tenant);
        assertThat(internalCustomerStore.update(tenant,legacy.id(),identityCommand("同城门店","HZ2","legacy",legacy.revision()),actor).customerName()).isEqualTo("同城门店");
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE crm_customer SET login_account='LOGIN-ONE' WHERE id=? AND tenant_id=?",other.id(),tenant)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(internalCustomerStore.customer(tenant,original.id())).isPresent();
        assertThat(internalCustomerStore.create(UUID.randomUUID().toString(),"OTHER-TENANT",identityCommand("同城门店",null,"Login-One",null),actor)).isNotNull();
    }

    @Test
    void concurrentCreatesCannotBypassSameCityValidation() throws Exception {
        UUID t=UUID.randomUUID(), a=UUID.randomUUID();
        queryStore.createCustomerArea(t,"HZ",new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("杭州地区",null,"ACTIVE",0,1),a);
        var start=new java.util.concurrent.CountDownLatch(1);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var tasks=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0;i<2;i++) { final int n=i; tasks.add(pool.submit(() -> {
                start.await();
                try { internalCustomerStore.create(t.toString(),"CONCURRENT-"+n,identityCommand("并发门店","HZ","concurrent-"+n,null),a.toString()); return true; }
                catch(com.rigour.shared.core.exception.BusinessException ex) { assertThat(ex.getMessage()).contains("同一城市"); return false; }
            })); }
            start.countDown();
            int succeeded=0; for(var task:tasks) if(task.get(20,java.util.concurrent.TimeUnit.SECONDS)) succeeded++;
            assertThat(succeeded).isEqualTo(1);
        }
    }

    @Test
    void customerFuzzyAccountAndBusinessDateRangeUseChinaCalendarDays() {
        String tenant=UUID.randomUUID().toString(),actor=UUID.randomUUID().toString();
        String[] times={"2026-09-03 15:59:59","2026-09-03 16:00:00","2026-09-04 15:59:59","2026-09-04 16:00:00"};
        for (int i=0;i<times.length;i++) {
            var c=internalCustomerStore.create(tenant,"DATE-"+i,identityCommand("日期门店"+i,null,"prefix-account-"+i,null),actor);
            jdbcTemplate.update("UPDATE crm_customer SET business_created_at=? WHERE id=? AND tenant_id=?",times[i],c.id(),tenant);
        }
        var day=java.time.LocalDate.of(2026,9,4);
        var filter=new CrmInternalCustomerStore.CustomerSearchCriteria(null,"日期",null,null,null,null,null,null,"businessCreatedAt","desc","account",day,day);
        var result=internalCustomerStore.customers(tenant,0,10,filter);
        assertThat(result.items()).extracting(item -> item.customerName()).containsExactly("日期门店2","日期门店1");
        assertThat(internalCustomerStore.customers(tenant,1,1,filter).items().getFirst().customerName()).isEqualTo("日期门店1");
        jdbcTemplate.update("UPDATE crm_customer SET business_created_by_name=CASE WHEN customer_code='DATE-2' THEN '张三' ELSE '李四' END WHERE tenant_id=?",tenant);
        var byCreator = new CrmInternalCustomerStore.CustomerSearchCriteria(null,"日期",null,null,null,null,null,null,"businessCreatedAt","desc","account",day,day,"张三");
        assertThat(internalCustomerStore.customers(tenant,0,10,byCreator).items()).extracting(item -> item.customerName()).containsExactly("日期门店2");
        assertThat(internalCustomerStore.creators(tenant)).containsExactlyInAnyOrder("张三","李四");
        assertThat(internalCustomerStore.creators(UUID.randomUUID().toString())).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void sameNameCustomersFollowEmployeeIdentityAndRetryIdempotently(boolean sameOwner, boolean alreadyPending) {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var type = CrmMasterDataObjectType.CUSTOMER; var run = start(tenant, connector, actor, type);
        var first = customerRecord("业务员门店规则");
        assertThat(store.importRecord(tenant, connector, run, type, first).created()).isEqualTo(1);
        var original = jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=?", tenant.toString());
        var fields = new LinkedHashMap<String,Object>(first.sourceFields());
        fields.put("clientGUID", "SECOND"); fields.put("clientNO", "SECOND"); fields.put("clientAccount", "second-account");
        fields.put("clientCity", "西安市"); fields.put("clientPhone", "13999999999");
        if (!sameOwner) fields.put("_employeeBySourceId", Map.of("STAFF-PRIMARY", Map.of("employeeCode", "EMP-SECOND", "employeeName", "另一员工")));
        var second = new SourceRecord("SECOND", "SECOND", first.sourceName(), "T", first.sourceCreatedAt(), first.sourceUpdatedAt(), fields);
        if (alreadyPending) {
            var missing = new LinkedHashMap<String,Object>(fields); missing.remove("_employeeBySourceId");
            assertThat(store.importRecord(tenant, connector, run, type,
                    new SourceRecord("SECOND", "SECOND", first.sourceName(), "T", first.sourceCreatedAt(), first.sourceUpdatedAt(), missing)).unmapped()).isEqualTo(1);
        }
        var result = store.importRecord(tenant, connector, run, type, second);
        assertThat(sameOwner ? result.repaired() : result.created()).isEqualTo(1);
        assertThat(store.importRecord(tenant, connector, run, type, second).duplicates()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?", Integer.class, tenant.toString())).isEqualTo(sameOwner ? 1 : 2);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM crm_customer WHERE tenant_id=? AND id=?", tenant.toString(), original.get("id"))).usingRecursiveComparison().isEqualTo(original);
        var binding = jdbcTemplate.queryForMap("SELECT primary_customer_source_id,independent_confirmed,independence_evidence FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECOND'", tenant.toString());
        assertThat(binding.get("independence_evidence").toString()).contains(sameOwner ? "业务员相同" : "业务员不同");
        assertThat(binding.get("primary_customer_source_id")).isEqualTo(sameOwner ? "CLIENT-GUID-1" : null);
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).hasSize(2);
    }

    @Test
    void confirmedIndependentSourcesAllowSameCityNameButNotSharedLoginAccounts() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; var run=start(tenant,connector,actor,type);
        var original=customerRecord("同名独立门店");
        assertThat(store.importRecord(tenant,connector,run,type,original).created()).isEqualTo(1);
        jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code=NULL WHERE tenant_id=?",tenant.toString());
        var f=new LinkedHashMap<String,Object>(original.sourceFields());
        f.put("clientGUID","SECOND"); f.put("clientNO","SECOND"); f.put("clientAccount","independent-login");
        var second=new SourceRecord("SECOND","SECOND",original.sourceName(),"T",original.sourceCreatedAt(),original.sourceUpdatedAt(),f);
        assertThat(store.importRecord(tenant,connector,run,type,second).unmapped()).isEqualTo(1);
        var originalParty=customerTargetId(tenant,connector);
        jdbcTemplate.update("UPDATE crm_source_binding SET target_id=? WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECOND'",originalParty,tenant.toString());
        long revision=sourceRevision(tenant,"SECOND");
        assertThatThrownBy(()->store.confirmIndependentCustomer(UUID.randomUUID(),connector,"SECOND",revision,false,"用户确认独立门店",actor)).hasMessageContaining("不存在");
        assertThatThrownBy(()->store.confirmIndependentCustomer(tenant,connector,"SECOND",revision+1,false,"用户确认独立门店",actor)).hasMessageContaining("版本");
        store.confirmIndependentCustomer(tenant,connector,"SECOND",revision,false,"用户确认独立门店",actor);
        assertThat(jdbcTemplate.queryForObject("SELECT independence_previous_target_id FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECOND'",byte[].class,tenant.toString())).isEqualTo(originalParty);
        assertThat(store.importRecord(tenant,connector,run,type,second).created()).isEqualTo(1);
        assertThat(store.importRecord(tenant,connector,run,type,second).duplicates()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(DISTINCT target_id) FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER'",Integer.class,tenant.toString())).isEqualTo(2);
        f.put("clientGUID","THIRD");f.put("clientNO","THIRD");
        f.put("_employeeBySourceId",Map.of("STAFF-PRIMARY",Map.of("employeeCode","OTHER-EMP","employeeName","不同业务员")));
        var third=new SourceRecord("THIRD","THIRD",original.sourceName(),"T",original.sourceCreatedAt(),original.sourceUpdatedAt(),f);
        assertThat(store.importRecord(tenant,connector,run,type,third).unmapped()).isEqualTo(1);
        store.confirmIndependentCustomer(tenant,connector,"THIRD",sourceRevision(tenant,"THIRD"),false,"独立但不能复用登录账号",actor);
        assertThat(store.importRecord(tenant,connector,run,type,third).unmapped()).isEqualTo(1);
        assertThatThrownBy(()->store.confirmIndependentCustomer(tenant,connector,"CLIENT-GUID-1",sourceRevision(tenant,"CLIENT-GUID-1"),false,"不能拆开已关联客户",actor)).hasMessageContaining("不能拆开");
    }

    @Test
    void confirmedNewCustomerMayKeepUnknownOwnerWithoutInventingOrErasingEmployees() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;var run=start(tenant,connector,actor,type);
        var original=customerRecord("缺少员工的新客户");var f=new LinkedHashMap<String,Object>(original.sourceFields());
        f.remove("_employeeBySourceId");
        var record=new SourceRecord(original.sourceId(),original.sourceCode(),original.sourceName(),"T",original.sourceCreatedAt(),original.sourceUpdatedAt(),f);
        assertThat(store.importRecord(tenant,connector,run,type,record).unmapped()).isEqualTo(1);
        store.confirmIndependentCustomer(tenant,connector,record.sourceId(),sourceRevision(tenant,record.sourceId()),true,"补录客户但员工保持待对应",actor);
        assertThat(store.importRecord(tenant,connector,run,type,record).created()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT owner_employee_code FROM crm_customer WHERE tenant_id=?",String.class,tenant.toString())).isNull();
        // Permission to create an unassigned customer does not authorize incomplete order attribution.
        assertThat(store.pendingCustomerRecords(tenant,connector)).hasSize(1);
        assertThat(store.externalObjectMappings(tenant,connector,run,type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("CONFLICT"));
        jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code='EMP-KNOWN',owner_employee_name_snapshot='已确认员工' WHERE tenant_id=?",tenant.toString());
        assertThat(store.importRecord(tenant,connector,run,type,record).unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT owner_employee_code FROM crm_customer WHERE tenant_id=?",String.class,tenant.toString())).isEqualTo("EMP-KNOWN");
    }

    @Test
    void cityManagerLookupUsesPersistedCustomerCityAndRejectsOtherTenants() {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;var run=start(tenant,connector,actor,type);
        store.importRecord(tenant,connector,run,type,customerRecord("城市负责人查询门店"));
        jdbcTemplate.update("UPDATE crm_customer SET region_code='DEFAULT-AREA' WHERE tenant_id=?",tenant.toString());
        long id=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        var employees=org.mockito.Mockito.mock(com.rigour.merchant.application.port.out.CrmEmployeeClient.class);
        var directory=org.mockito.Mockito.mock(com.rigour.merchant.application.port.out.HrEmployeeDirectoryClient.class);
        var attribution=new com.rigour.merchant.infrastructure.persistence.repository.JdbcCustomerOrderAttributionStore(jdbcTemplate,employees);
        org.springframework.test.util.ReflectionTestUtils.setField(attribution,"directory",directory);
        org.mockito.Mockito.when(directory.cityManagers(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.eq(List.of("上海市"))))
                .thenReturn(Map.of("上海市",new com.rigour.merchant.application.port.out.HrEmployeeDirectoryClient.CityManager("CITY-LEADER","城市总",22L,"上海市")));
        var result=attribution.cityManager(tenant.toString(),id);
        assertThat(result.employeeCode()).isEqualTo("CITY-LEADER");
        assertThat(result.reason()).contains("上海市","城市总");
        assertThatThrownBy(()->attribution.cityManager(UUID.randomUUID().toString(),id)).isInstanceOf(BusinessException.class);
        jdbcTemplate.update("UPDATE crm_customer SET region_code=NULL WHERE id=?",id);
        assertThatThrownBy(()->attribution.cityManager(tenant.toString(),id)).hasMessageContaining("经营城市尚未确认");
    }

    @Test
    void missingSourceStaffUsesVerifiedCityManagerWithoutInventingSourceStaffOrReplacingExistingOwner() {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; var run=start(tenant,connector,actor,type);
        var original=customerRecord("默认城市负责人的门店");
        var fields=new LinkedHashMap<String,Object>(original.sourceFields());
        fields.put("staffID","0"); fields.put("staffName",""); fields.put("_employeeBySourceId",Map.of());
        fields.put("_defaultCityManager",Map.of("employeeCode","CITY-MANAGER","employeeName","城市负责人",
                "departmentId",22,"departmentName","沈阳市","reason","来源业务员未设置，按沈阳市城市负责人默认归属"));
        var source=new SourceRecord(original.sourceId(),original.sourceCode(),original.sourceName(),"T",
                original.sourceCreatedAt(),original.sourceUpdatedAt(),fields);
        assertThat(store.importRecord(tenant,connector,run,type,source).created()).isEqualTo(1);
        long id=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        var created=internalCustomerStore.customer(tenant.toString(),id).orElseThrow();
        assertThat(created.ownerEmployeeCode()).isEqualTo("CITY-MANAGER");
        assertThat(created.remark()).contains("默认归属");
        assertThat(jdbcTemplate.queryForObject("SELECT source_staff_id FROM crm_sales_assignment WHERE tenant_id=? AND assignment_type='PRIMARY' AND status='ACTIVE'",
                String.class,CrmUuidCodec.encode(tenant))).isNull();
        jdbcTemplate.update("UPDATE crm_customer SET owner_employee_code='LOCAL',owner_employee_name_snapshot='已确认员工' WHERE tenant_id=?",tenant.toString());
        for(int n=0;n<2;n++) {
            store.importRecord(tenant,connector,run,type,source);
            assertThat(internalCustomerStore.customer(tenant.toString(),id).orElseThrow().ownerEmployeeCode()).isEqualTo("LOCAL");
        }
        fields.put("staffID","UNMAPPED-EXPLICIT-STAFF");
        var changed=new SourceRecord(source.sourceId(),source.sourceCode(),source.sourceName(),"T",source.sourceCreatedAt(),source.sourceUpdatedAt(),fields);
        assertThat(store.importRecord(tenant,connector,run,type,changed).unmapped()).isEqualTo(1);
    }

    @Test
    void missingSourceStaffPreservesExistingExternalOwnerAndAllowsMasterUpdates() {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;var run=start(tenant,connector,actor,type);
        var original=customerRecord("来源临时未分配销售的客户");
        assertThat(store.importRecord(tenant,connector,run,type,original).created()).isEqualTo(1);
        jdbcTemplate.update("UPDATE crm_customer SET region_code='DEFAULT-AREA' WHERE tenant_id=?", tenant.toString());
        long id=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        var before=internalCustomerStore.customer(tenant.toString(),id).orElseThrow();
        var fields=new LinkedHashMap<String,Object>(original.sourceFields());
        fields.put("staffID","0");fields.put("staffName","");fields.put("_employeeBySourceId",Map.of());
        fields.put("clientPhone","13900000123");
        var source=new SourceRecord(original.sourceId(),original.sourceCode(),original.sourceName(),"T",
                original.sourceCreatedAt(),original.sourceUpdatedAt(),fields);
        for(int repeat=0;repeat<2;repeat++) {
            assertThat(store.importRecord(tenant,connector,run,type,source).unmapped()).isZero();
            var after=internalCustomerStore.customer(tenant.toString(),id).orElseThrow();
            assertThat(after.ownerEmployeeCode()).isEqualTo(before.ownerEmployeeCode());
            assertThat(after.contactPhone()).isEqualTo("13900000123");
            assertThat(after.businessCreatedAt()).isEqualTo(before.businessCreatedAt());
            assertThat(store.externalObjectMappings(tenant,connector,run,type)).singleElement()
                    .satisfies(mapping->assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
        }
        fields.put("staffID","UNMAPPED-STAFF");
        var changed=new SourceRecord(source.sourceId(),source.sourceCode(),source.sourceName(),"T",
                source.sourceCreatedAt(),source.sourceUpdatedAt(),fields);
        assertThat(store.importRecord(tenant,connector,run,type,changed).unmapped()).isEqualTo(1);
        assertThat(internalCustomerStore.customer(tenant.toString(),id).orElseThrow().ownerEmployeeCode())
                .isEqualTo(before.ownerEmployeeCode());
    }

    @Test
    void missingSourceStaffKeepsExplicitLocalAssignmentAcrossRepeatedSyncOnly() {
        UUID tenant = UUID.randomUUID(), connector = UUID.randomUUID(), actor = UUID.randomUUID();
        var type = CrmMasterDataObjectType.CUSTOMER;
        var run = start(tenant, connector, actor, type);
        var original = customerRecord("已人工指定归属的门店");
        var fields = new LinkedHashMap<String, Object>(original.sourceFields());
        fields.put("staffID", "0");
        fields.put("staffName", "");
        fields.put("_employeeBySourceId", Map.of());
        var source = new SourceRecord(original.sourceId(), original.sourceCode(), original.sourceName(), "T",
                original.sourceCreatedAt(), original.sourceUpdatedAt(), fields);
        assertThat(store.importRecord(tenant, connector, run, type, source).unmapped()).isEqualTo(1);
        store.confirmIndependentCustomer(tenant, connector, source.sourceId(), sourceRevision(tenant, source.sourceId()),
                true, "用户确认独立建档，随后人工指定归属", actor);
        assertThat(store.importRecord(tenant, connector, run, type, source).created()).isEqualTo(1);
        long id = jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?", Long.class, tenant.toString());
        var before = internalCustomerStore.customer(tenant.toString(), id).orElseThrow();
        org.mockito.Mockito.when(employeeClient.owner(tenant.toString(), "EMP-LOCAL"))
                .thenReturn(new com.rigour.merchant.application.port.out.CrmEmployeeClient.Owner(
                        "EMP-LOCAL", "人工确认员工", true, null, 1));
        org.mockito.Mockito.when(assignmentTargets.byEmployee(tenant.toString(), "EMP-LOCAL"))
                .thenReturn(new com.rigour.tenant.iam.api.v1.model.CustomerAssignmentTargetView(
                        tenant, null, "EMP-LOCAL", "人工确认员工", null, true, null, 0,
                        new com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView.Limit("ALL", List.of())));
        responsibilityStore.transfer(tenant.toString(), id,
                new com.rigour.merchant.api.v1.CustomerResponsibilityApi.Change(
                        "EMP-LOCAL", "DEFAULT-AREA", before.revision(), "用户授权临时归属"), actor.toString());

        for (int repeat = 0; repeat < 2; repeat++) {
            assertThat(store.importRecord(tenant, connector, run, type, source).unmapped()).isZero();
            var current = internalCustomerStore.customer(tenant.toString(), id).orElseThrow();
            assertThat(current.ownerEmployeeCode()).isEqualTo("EMP-LOCAL");
            assertThat(current.regionCode()).isEqualTo("DEFAULT-AREA");
            assertThat(current.businessCreatedAt()).isEqualTo(before.businessCreatedAt());
            assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                    .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
        }
        assertThat(jdbcTemplate.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(source_fields_json,'$.staffID'))"
                + " FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER'",
                String.class, tenant.toString())).isEqualTo("0");

        // 来源已填另一业务员但尚未映射时，不能借人工归属跳过来源核验。
        fields.put("staffID", "UNMAPPED-STAFF");
        var changedSource = new SourceRecord(source.sourceId(), source.sourceCode(), source.sourceName(), "T",
                source.sourceCreatedAt(), source.sourceUpdatedAt(), fields);
        assertThat(store.importRecord(tenant, connector, run, type, changedSource).unmapped()).isEqualTo(1);
        assertThat(internalCustomerStore.customer(tenant.toString(), id).orElseThrow().ownerEmployeeCode())
                .isEqualTo("EMP-LOCAL");
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("CONFLICT"));

        // 来源补齐真实业务员后替换临时部门负责人；重放不重复记历史。
        fields.put("_employeeBySourceId", Map.of("UNMAPPED-STAFF",
                Map.of("employeeCode", "EMP-FORMAL", "employeeName", "正式业务员")));
        var completed = new SourceRecord(source.sourceId(), source.sourceCode(), source.sourceName(), "T",
                source.sourceCreatedAt(), source.sourceUpdatedAt(), fields);
        for (int repeat=0; repeat<2; repeat++) {
            assertThat(store.importRecord(tenant, connector, run, type, completed).unmapped()).isZero();
            var current=internalCustomerStore.customer(tenant.toString(), id).orElseThrow();
            assertThat(current.ownerEmployeeCode()).isEqualTo("EMP-FORMAL");
            assertThat(current.regionCode()).isEqualTo("DEFAULT-AREA");
        }
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer_responsibility_history"
                + " WHERE tenant_id=? AND customer_id=? AND old_employee_code='EMP-LOCAL'"
                + " AND new_employee_code='EMP-FORMAL'", Long.class, tenant.toString(), id)).isEqualTo(1);
        assertThat(store.externalObjectMappings(tenant, connector, run, type)).singleElement()
                .satisfies(mapping -> assertThat(mapping.mappingStatus()).isEqualTo("ACTIVE"));
    }

    private long sourceRevision(UUID tenant,String sourceId) {
        return jdbcTemplate.queryForObject("SELECT revision FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER' AND source_object_id=?",Long.class,tenant.toString(),sourceId);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1})
    void sameCityCustomerWithUnresolvedBindingDoesNotAbortSync(int deleted) {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; var run=start(tenant,connector,actor,type);
        var original=customerRecord("已有待核对来源的门店");
        assertThat(store.importRecord(tenant,connector,run,type,original).created()).isEqualTo(1);
        jdbcTemplate.update("UPDATE crm_source_binding SET binding_status='UNRESOLVED',deleted=?"
                + " WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER'", deleted,tenant.toString());
        var fields=new LinkedHashMap<String,Object>(original.sourceFields());
        fields.put("clientGUID","SECOND"); fields.put("clientNO","SECOND"); fields.put("clientAccount","another-login");
        var second=new SourceRecord("SECOND","SECOND",original.sourceName(),"T",original.sourceCreatedAt(),original.sourceUpdatedAt(),fields);
        assertThat(store.importRecord(tenant,connector,run,type,second).unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=?",Integer.class,tenant.toString())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT resolution_error_code FROM crm_source_binding"
                + " WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECOND'",String.class,tenant.toString()))
                .isEqualTo("CUSTOMER_IDENTITY_REVIEW_REQUIRED");
    }

    @Test
    void sourceDuplicateAccountIsPendingWithoutCreatingAnotherCustomer() {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; var run=start(tenant,connector,actor,type);
        var original=customerRecord("原门店");
        assertThat(store.importRecord(tenant,connector,run,type,original).created()).isEqualTo(1);
        var f=new LinkedHashMap<String,Object>(original.sourceFields()); f.put("clientGUID","SECOND-IDENTITY"); f.put("clientNO","SECOND-CODE"); f.put("clientCompanyName","不同名门店");
        var conflict=store.importRecord(tenant,connector,run,type,new SourceRecord("SECOND-IDENTITY","SECOND-CODE","不同名门店","T",original.sourceCreatedAt(),original.sourceUpdatedAt(),f));
        assertThat(conflict.unmapped()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=? AND deleted=0",Integer.class,tenant.toString())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT binding_status FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND source_object_id='SECOND-IDENTITY'",String.class,tenant.toString())).isEqualTo("UNRESOLVED");
    }

    @Test
    void accountAndRealBindingFiltersApplyBeforePaginationAndRespectTenant() {
        UUID t=UUID.randomUUID(), a=UUID.randomUUID(), connector=UUID.randomUUID(); String tenant=t.toString();
        queryStore.createCustomerArea(t,"ZJ",new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("浙江省",null,"ACTIVE",0,1),a);
        queryStore.createCustomerArea(t,"HZ",new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("杭州市","ZJ","ACTIVE",0,1),a);
        queryStore.createCustomerArea(t,"HZ_CHILD",new com.rigour.merchant.api.v1.model.CrmCustomerAreaCommand("余杭区","HZ","ACTIVE",0,1),a);
        for (int i=0;i<5;i++) {
            var c=internalCustomerStore.create(tenant,"DHB-LINK-"+i,identityCommand("账号测试"+i,i==0?"HZ":"HZ_CHILD","account-"+i,null),a.toString());
            jdbcTemplate.update("UPDATE crm_customer SET party_id=UUID_TO_BIN(?) WHERE tenant_id=? AND id=?",UUID.randomUUID().toString(),tenant,c.id());
            byte[] party=jdbcTemplate.queryForObject("SELECT party_id FROM crm_customer WHERE tenant_id=? AND id=?",byte[].class,tenant,c.id());
            // Even a filled account does not imply an established source association.
            if (i<3) jdbcTemplate.update("INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,target_type,target_id,binding_status,source_fields_json,source_payload_hash,synced_at,created_time,updated_time) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER',?,'PARTY',?,'RESOLVED',JSON_OBJECT(),REPEAT('0',64),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),tenant,connector.toString(),"S"+i,party);
        }
        var linked=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,"ZJ",null,null,null,"businessCreatedAt","asc",null,null,null,null,"LINKED");
        var page=internalCustomerStore.customers(tenant,1,1,linked);
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.items()).hasSize(1).allSatisfy(v -> assertThat(v.dhbLinked()).isTrue());
        var missing=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,"HZ",null,null,null,"businessCreatedAt","asc",null,null,null,null,"UNLINKED");
        assertThat(internalCustomerStore.customers(tenant,0,10,missing).total()).isEqualTo(2);
        var account=new CrmInternalCustomerStore.CustomerSearchCriteria(null,null,null,null,"ZJ",null,null,null,"businessCreatedAt","asc","account-1",null,null,null,"LINKED");
        assertThat(internalCustomerStore.customers(tenant,0,10,account).items()).extracting(v -> v.loginAccount()).containsExactly("account-1");
        assertThat(internalCustomerStore.customers(UUID.randomUUID().toString(),0,10,linked).items()).isEmpty();
    }

    @Test
    void nativeShippingAddressesAreSeparateScopedAndTransactional() {
        String tenant=UUID.randomUUID().toString(), actor=UUID.randomUUID().toString();
        var shipping=new com.rigour.merchant.api.v1.model.CustomerShippingAddressCommand("单位","收货人甲","13800000001","浙江省 杭州市 西湖区","一号路1号",true,null);
        var command=new com.rigour.merchant.api.v1.model.InternalCustomerCommand("独立地址客户",null,null,null,null,null,null,null,null,"postpaid",null,"ACTIVE",null,null,"login-shipping",shipping);
        var customer=internalCustomerStore.create(tenant,"SHIP-CUSTOMER",command,actor);
        assertThat(customer.loginAccount()).isEqualTo("login-shipping");
        assertThat(customer.contactName()).isEqualTo("收货人甲");
        var first=shippingStore.addresses(tenant,customer.id()).getFirst();
        var second=shippingStore.save(tenant,customer.id(),null,new com.rigour.merchant.api.v1.model.CustomerShippingAddressCommand(null,"收货人乙","13800000002","浙江省 杭州市 西湖区","二号路2号",true,null),actor);
        var addresses=shippingStore.addresses(tenant,customer.id());
        assertThat(addresses).hasSize(2);assertThat(addresses.stream().filter(com.rigour.merchant.api.v1.model.CustomerShippingAddressView::defaultAddress).count()).isEqualTo(1);
        assertThat(internalCustomerStore.customer(tenant,customer.id()).orElseThrow().contactPhone()).isEqualTo("13800000002");
        assertThatThrownBy(()->shippingStore.save(tenant,customer.id(),first.id(),new com.rigour.merchant.api.v1.model.CustomerShippingAddressCommand(null,"失效修改","13800000003","浙江省 杭州市","三号路",false,first.revision()),actor)).hasMessageContaining("已被修改");
        assertThatThrownBy(()->shippingStore.addresses(UUID.randomUUID().toString(),customer.id())).isInstanceOf(RuntimeException.class);
        shippingStore.delete(tenant,customer.id(),second.id(),second.revision(),actor);
        assertThat(shippingStore.addresses(tenant,customer.id()).getFirst().defaultAddress()).isTrue();
        assertThat(internalCustomerStore.customer(tenant,customer.id()).orElseThrow().contactName()).isEqualTo("收货人甲");
        var bad=new com.rigour.merchant.api.v1.model.InternalCustomerCommand("回滚客户",null,null,null,null,null,null,null,null,"postpaid",null,"ACTIVE",null,null,"login-bad",new com.rigour.merchant.api.v1.model.CustomerShippingAddressCommand(null,"",null,null,null,true,null));
        assertThatThrownBy(()->internalCustomerStore.create(tenant,"SHIP-BAD",bad,actor)).hasMessageContaining("收货人不能为空");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer WHERE tenant_id=? AND customer_code='SHIP-BAD'",Integer.class,tenant)).isZero();
    }

    @Test
    void dhbSyncRefreshesOwnerOnExistingCustomerAndRecordsHistoryOnce() {
        UUID tenant=UUID.randomUUID(), connector=UUID.randomUUID(), actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER; var run=start(tenant,connector,actor,type);
        var initial=customerRecord("归属变更门店");
        store.importRecord(tenant,connector,run,type,initial);
        long id=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        var before=jdbcTemplate.queryForMap("SELECT created_time,business_created_at,customer_code FROM crm_customer WHERE id=?",id);
        // 曾手工维护过的客户也不能漏掉订货宝本次业务员变更。
        jdbcTemplate.update("UPDATE crm_customer SET owner_management_mode='LOCAL',created_by='MANUAL',updated_by='MANUAL' WHERE id=?",id);
        var fields=new LinkedHashMap<String,Object>(initial.sourceFields());
        fields.put("staffID","NEW-STAFF"); fields.put("staffName","新业务员");
        fields.put("_employeeBySourceId",Map.of("NEW-STAFF",Map.of("employeeCode","NEW-EMP","employeeName","新业务员")));
        var changed=new SourceRecord(initial.sourceId(),initial.sourceCode(),initial.sourceName(),initial.sourceStatus(),initial.sourceCreatedAt(),Instant.parse("2026-11-10T01:00:00Z"),fields);
        store.importRecord(tenant,connector,run,type,changed);
        assertThat(jdbcTemplate.queryForObject("SELECT owner_employee_code FROM crm_customer WHERE id=?",String.class,id)).isEqualTo("NEW-EMP");
        assertThat(jdbcTemplate.queryForMap("SELECT created_time,business_created_at,customer_code FROM crm_customer WHERE id=?",id)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer_responsibility_history WHERE tenant_id=? AND customer_id=? AND new_employee_code='NEW-EMP'",Long.class,tenant.toString(),id)).isEqualTo(1);
        store.importRecord(tenant,connector,run,type,changed);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM crm_customer_responsibility_history WHERE tenant_id=? AND customer_id=? AND new_employee_code='NEW-EMP'",Long.class,tenant.toString(),id)).isEqualTo(1);
    }

    @Test
    void unresolvedPrimaryCustomerCannotProvideStaleOwner() {
        UUID tenant=UUID.randomUUID(),connector=UUID.randomUUID(),actor=UUID.randomUUID();
        var type=CrmMasterDataObjectType.CUSTOMER;var run=start(tenant,connector,actor,type);
        store.importRecord(tenant,connector,run,type,customerRecord("来源归属待核对门店"));
        long id=jdbcTemplate.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",Long.class,tenant.toString());
        jdbcTemplate.update("UPDATE crm_source_binding SET binding_status='UNRESOLVED' WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER'",tenant.toString());
        var hr=org.mockito.Mockito.mock(com.rigour.merchant.application.port.out.CrmEmployeeClient.class);
        var attribution=new com.rigour.merchant.infrastructure.persistence.repository.JdbcCustomerOrderAttributionStore(jdbcTemplate,hr);
        assertThatThrownBy(()->attribution.read(tenant.toString(),id)).isInstanceOf(BusinessException.class).hasMessageContaining("客户来源归属尚未核对");
        org.mockito.Mockito.verifyNoInteractions(hr);
        jdbcTemplate.update("UPDATE crm_source_binding SET binding_status='RESOLVED' WHERE tenant_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER'",tenant.toString());
        assertThat(attribution.read(tenant.toString(),id).customerId()).isEqualTo(id);
    }

    private UUID start(
            UUID tenantId, UUID connectorId, UUID actorId, CrmMasterDataObjectType type) {
        if (type == CrmMasterDataObjectType.CUSTOMER && jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM crm_source_binding WHERE tenant_id=UUID_TO_BIN(?) AND connector_id=UUID_TO_BIN(?) AND source_object_type='CUSTOMER_AREA' AND source_object_id='DEFAULT-AREA'", Integer.class, tenantId.toString(), connectorId.toString()) == 0) {
            seedHistoricalArea(tenantId, connectorId, actorId, "DEFAULT-AREA", "上海市");
        }
        return store.startRun(tenantId, connectorId, actorId, type, 100, "TEST");
    }

    private com.rigour.merchant.api.v1.model.DictionaryView seedHistoricalArea(
            UUID tenant, UUID connector, UUID actor, String sourceId, String name) {
        var area = queryStore.createCustomerArea(tenant, sourceId,
                new CrmCustomerAreaCommand(name, null, "ACTIVE", 0, 0), actor);
        jdbcTemplate.update("""
                INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,
                    source_object_id,target_type,target_id,binding_status,source_fields_json,source_payload_hash,
                    synced_at,created_time,updated_time)
                VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'DINGHUOBAO','CUSTOMER_AREA',
                    ?,'CUSTOMER_AREA',UUID_TO_BIN(?),'RESOLVED',JSON_OBJECT(),REPEAT('0',64),
                    UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), tenant.toString(), connector.toString(), sourceId, area.id().toString());
        return area;
    }

    private void finish(
            UUID tenantId,
            UUID connectorId,
            UUID runId,
            CrmMasterDataObjectType type,
            ImportResult result) {
        long fetched =
                result.created()
                        + result.changed()
                        + result.repaired()
                        + result.duplicates()
                        + result.rejected()
                        + result.unmapped();
        store.completeRun(
                tenantId,
                connectorId,
                runId,
                type,
                new RunStatistics(
                        fetched,
                        result.created(),
                        result.changed(),
                        result.repaired(),
                        result.duplicates(),
                        0,
                        result.rejected(),
                        1),
                true);
    }

    private byte[] customerTargetId(UUID tenantId, UUID connectorId) {
        return jdbcTemplate.queryForObject(
                """
                SELECT target_id FROM crm_source_binding
                 WHERE tenant_id=? AND connector_id=? AND source_object_type='CUSTOMER'
                   AND source_object_id='CLIENT-GUID-1'
                """,
                byte[].class,
                CrmUuidCodec.encode(tenantId),
                CrmUuidCodec.encode(connectorId));
    }

    private long partyVersion(UUID tenantId, byte[] partyId) {
        return jdbcTemplate.queryForObject(
                """
                SELECT revision FROM crm_party WHERE tenant_id=? AND id=?
                """,
                Long.class,
                CrmUuidCodec.encode(tenantId),
                partyId);
    }

    private Map<String, Object> internalCustomerClassification(UUID tenantId, byte[] partyId) {
        return jdbcTemplate.queryForMap(
                """
                SELECT customer_type_code, region_code
                  FROM crm_customer
                 WHERE tenant_id=? AND party_id=? AND deleted=0
                """,
                tenantId.toString(),
                partyId);
    }

    private String sourcePresence(UUID tenantId, UUID connectorId) {
        return jdbcTemplate.queryForObject(
                """
                SELECT source_presence FROM crm_source_binding
                 WHERE tenant_id=? AND connector_id=? AND source_object_type='ADDRESS'
                   AND source_object_id='ADDR-GUID-1'
                """,
                String.class,
                CrmUuidCodec.encode(tenantId),
                CrmUuidCodec.encode(connectorId));
    }

    private static SourceRecord customerRecord(String name) {
        return new SourceRecord(
                "CLIENT-GUID-1",
                "C-001",
                name,
                "T",
                Instant.parse("2026-07-01T00:00:00Z"),
                Instant.parse("2026-08-01T00:00:00Z"),
                mapOf(
                        "clientGUID",
                        "CLIENT-GUID-1",
                        "clientNO",
                        "C-001",
                        "clientAccount",
                        "customer001",
                        "clientCompanyName",
                        name,
                        "clientStatus",
                        "T",
                        "clientTrueName",
                        "张三",
                        "clientPhone",
                        "13800000000",
                        "clientEmail",
                        "customer@example.com",
                        "clientAdd",
                        "上海市浦东新区世纪大道1号",
                        "clientClearingForm",
                        "PREPAID",
                        "clientTypeName",
                        "VIP",
                        "clientAreaName",
                        "华东",
                        "clientCity",
                        "上海",
                        "Inviter",
                        "李四",
                        "clientAbout",
                        "来源字段完整保留",
                        "futureField", 42,
                        "clientArea", "DEFAULT-AREA",
                        "staffID", "STAFF-PRIMARY",
                        "staffName", "订货宝来源名称",
                        "_employeeBySourceId", Map.of("STAFF-PRIMARY", Map.of("employeeCode", "EMP-PRIMARY", "employeeName", "本系统员工"))));
    }

    private static SourceRecord customerRecordWithTypeArea(
            String typeSourceId, String areaSourceId) {
        SourceRecord base = customerRecord("示例客户");
        Map<String, Object> fields = new LinkedHashMap<>(base.sourceFields());
        fields.put("clientType", typeSourceId);
        fields.put("clientArea", areaSourceId);
        return new SourceRecord(
                base.sourceId(),
                base.sourceCode(),
                base.sourceName(),
                base.sourceStatus(),
                base.sourceCreatedAt(),
                base.sourceUpdatedAt(),
                fields);
    }

    private static SourceRecord customerRecordWithAssignments() {
        SourceRecord base = customerRecord("含主辅业务员客户");
        Map<String, Object> fields = new LinkedHashMap<>(base.sourceFields());
        fields.put("staffID", "STAFF-PRIMARY,STAFF-SECONDARY");
        fields.put("staffName", "张三,李四");
        fields.put(
                "_employeeBySourceId",
                Map.of(
                        "STAFF-PRIMARY",
                                Map.of("employeeCode", "RY202608220001", "employeeName", "张三"),
                        "STAFF-SECONDARY",
                                Map.of("employeeCode", "RY202608220002", "employeeName", "李四")));
        return new SourceRecord(
                base.sourceId(),
                base.sourceCode(),
                base.sourceName(),
                base.sourceStatus(),
                base.sourceCreatedAt(),
                base.sourceUpdatedAt(),
                fields);
    }

    private static SourceRecord addressRecord(String sourceId, String addressId) {
        return new SourceRecord(
                sourceId,
                addressId,
                "上海仓",
                "T",
                null,
                Instant.parse("2026-08-01T00:30:00Z"),
                mapOf(
                        "addressId",
                        addressId,
                        "addressGuid",
                        sourceId,
                        "clientGuid",
                        "CLIENT-GUID-1",
                        "clientNum",
                        "C-001",
                        "consignee",
                        "上海仓",
                        "contact",
                        "张三",
                        "phone",
                        "13800000000",
                        "address",
                        "上海市浦东新区",
                        "addressDetail",
                        "世纪大道1号",
                        "isDefault",
                        "T"));
    }

    private static Map<String, Object> mapOf(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put(String.valueOf(values[index]), values[index + 1]);
        }
        return result;
    }

}
