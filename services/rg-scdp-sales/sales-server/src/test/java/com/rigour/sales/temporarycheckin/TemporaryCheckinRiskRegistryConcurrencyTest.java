package com.rigour.sales.temporarycheckin;

import static org.assertj.core.api.Assertions.assertThat;

import com.rigour.sales.infrastructure.persistence.SalesUuidCodec;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

/** 真实 MySQL 验证登记避开源行锁、并发编号稳定及外层只读事务恢复；仅使用合成数据。 */
@Testcontainers(disabledWithoutDocker=true)
class TemporaryCheckinRiskRegistryConcurrencyTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql:8.4")
            .withDatabaseName("rigour_sales_work").withUsername("registry_test").withPassword("synthetic_registry_password");
    static final UUID TENANT=new UUID(10,1),PERSON=new UUID(20,1),STORE=new UUID(30,1);
    static final Instant NOW=Instant.parse("2026-10-13T02:00:00Z");
    final ObjectMapper json=new ObjectMapper();
    DriverManagerDataSource data;
    JdbcTemplate jdbc;
    DataSourceTransactionManager manager;
    TemporaryCheckinRiskService service;

    @BeforeAll static void migrate() {
        Flyway.configure().locations("classpath:db/migration","classpath:db/bootstrap")
                .dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).load().migrate();
    }

    @BeforeEach void prepare() {
        data=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
        var connectionProperties=new Properties();
        connectionProperties.setProperty("connectionTimeZone","UTC");
        connectionProperties.setProperty("forceConnectionTimeZoneToSession","true");
        // 所有登记连接都限制等待；旧 RR 实现会在源行锁测试中明确失败，不依赖释放锁才能退出。
        connectionProperties.setProperty("sessionVariables","innodb_lock_wait_timeout=2");
        data.setConnectionProperties(connectionProperties);
        jdbc=new JdbcTemplate(data);
        for(String table:List.of("temp_sales_checkin_risk_audio","temp_sales_checkin_risk_device",
                "temp_sales_checkin_submission","temp_sales_checkin_store","temp_sales_checkin_salesperson"))
            jdbc.update("DELETE FROM "+table);
        jdbc.update("""
                INSERT INTO temp_sales_checkin_salesperson(id,tenant_id,name,city,employment_status,status,created_at,updated_at)
                VALUES(?,?,'合成销售','北京','在职','ACTIVE',?,?)
                """,bin(PERSON),bin(TENANT),utc(NOW),utc(NOW));
        jdbc.update("""
                INSERT INTO temp_sales_checkin_store(id,tenant_id,client_store_id,city,attribute,name,operating_status,contact_name,
                    area_range,facility_count,business_types_json,intended_businesses_json,cooperation_intent,tags_json,status,created_at,updated_at)
                VALUES(?,?,?,'北京','台球','合成门店','营业中','合成联系人','100平','10',JSON_ARRAY(),JSON_ARRAY(),'待沟通',JSON_ARRAY(),'ACTIVE',?,?)
                """,bin(STORE),bin(TENANT),bin(UUID.randomUUID()),utc(NOW),utc(NOW));
        var properties=new TemporaryCheckinProperties();properties.setTenantId(TENANT.toString());
        manager=new DataSourceTransactionManager(data);
        service=new TemporaryCheckinRiskService(new TemporaryCheckinRiskRepository(jdbc),properties,
                Clock.fixed(NOW,ZoneOffset.UTC),manager);
    }

    @Test void registersWhileAnotherTransactionStillHoldsTheSubmissionRowLock() throws Exception {
        UUID submission=submission(hash(1),hash(1000));
        assertDefaultIsolation();
        try(var locked=data.getConnection()) {
            locked.setAutoCommit(false);
            try {
                try(var statement=locked.prepareStatement("SELECT id FROM temp_sales_checkin_submission WHERE id=? FOR UPDATE")) {
                    statement.setBytes(1,bin(submission));
                    try(var rows=statement.executeQuery()) {assertThat(rows.next()).isTrue();}
                }
                // 此处始终保留另一连接的排他锁，确保成功来自登记事务的非锁定源读取。
                service.ensureRegistry();
                assertThat(locked.getAutoCommit()).isFalse();
                assertThat(registryIds("device")).hasSize(1);
                assertThat(registryIds("audio")).hasSize(1);
            } finally {locked.rollback();}
        }
        assertDefaultIsolation();
    }

    @Test void eightConcurrentRegistrationsKeepUniqueGroupsAndExistingIdsAcrossThreeRounds() throws Exception {
        submission(hash(1),hash(1000));service.ensureRegistry();
        Map<String,Long> devices=registryIds("device"),audios=registryIds("audio");
        assertThat(devices).hasSize(1);assertThat(audios).hasSize(1);
        try(var executor=Executors.newFixedThreadPool(8)) {
            for(int round=0;round<3;round++) {
                for(int index=0;index<8;index++)
                    submission(hash(10+round*8+index),hash(2000+round*8+(index<4?0:index)));
                var start=new CyclicBarrier(8);
                List<Future<?>> calls=new ArrayList<>();
                for(int index=0;index<8;index++)calls.add(executor.submit(()->{
                    start.await(5,TimeUnit.SECONDS);service.ensureRegistry();return null;
                }));
                for(var call:calls)call.get(15,TimeUnit.SECONDS);
                var nextDevices=registryIds("device");var nextAudios=registryIds("audio");
                assertThat(nextDevices).hasSize(1+(round+1)*8).containsAllEntriesOf(devices);
                assertThat(nextAudios).hasSize(1+(round+1)*5).containsAllEntriesOf(audios);
                devices=nextDevices;audios=nextAudios;
            }
        }
        service.ensureRegistry();
        assertThat(registryIds("device")).isEqualTo(devices);
        assertThat(registryIds("audio")).isEqualTo(audios);
        assertDefaultIsolation();
    }

    @Test void registrationCommitsIndependentlyAndRestoresTheReadOnlyRepeatableReadOuterTransaction() {
        submission(hash(1),hash(1000));
        var outer=new TransactionTemplate(manager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);outer.setReadOnly(true);
        outer.executeWithoutResult(status->{
            jdbc.execute((ConnectionCallback<Void>)connection->{
                assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                assertThat(connection.isReadOnly()).isTrue();
                long connectionId=jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class);
                service.ensureRegistry();
                assertThat(jdbc.queryForObject("SELECT CONNECTION_ID()",Long.class)).isEqualTo(connectionId);
                assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                assertThat(connection.isReadOnly()).isTrue();
                assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                        .isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                return null;
            });
            status.setRollbackOnly();
        });
        // 外层回滚后仍可从新连接读取到编号，证明登记使用独立提交的事务。
        assertThat(registryIds("device")).hasSize(1);
        assertThat(registryIds("audio")).hasSize(1);
        assertDefaultIsolation();
    }

    private void assertDefaultIsolation() {
        assertThat(jdbc.queryForObject("SELECT @@GLOBAL.transaction_isolation",String.class)).isEqualTo("REPEATABLE-READ");
        jdbc.execute((ConnectionCallback<Void>)connection->{
            assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
            assertThat(connection.isReadOnly()).isFalse();return null;
        });
        assertThat(jdbc.queryForObject("SELECT @@SESSION.innodb_lock_wait_timeout",Integer.class)).isEqualTo(2);
    }

    private Map<String,Long> registryIds(String kind) {
        String key=kind.equals("device")?"token_hash":"CONCAT(sha256,':',size_bytes)";
        Map<String,Long> ids=new LinkedHashMap<>();
        jdbc.query("SELECT "+key+" registry_key,id FROM temp_sales_checkin_risk_"+kind+" WHERE tenant_id=?",
                (org.springframework.jdbc.core.RowCallbackHandler)row->ids.put(row.getString("registry_key"),row.getLong("id")),bin(TENANT));
        return ids;
    }

    private UUID submission(String device,String sha) {
        UUID id=UUID.randomUUID(),segment=UUID.randomUUID();
        String audio=json.writeValueAsString(List.of(Map.of("segmentId",segment.toString(),"objectKey","fixture/audio/"+segment,
                "sha256",sha,"sizeBytes",100,"originalFilename","合成录音.wav","contentType","audio/wav","uploadedAt",NOW.toString())));
        jdbc.update("""
                INSERT INTO temp_sales_checkin_submission(id,tenant_id,client_submission_id,submission_key_hash,status,city,
                    salesperson_id,salesperson_name_snapshot,store_id,store_name_snapshot,customer_name,visit_result,
                    privacy_accepted,created_at,updated_at,submitted_at,device_token_hash,audio_segments_json,
                    storefront_photo_object_key,storefront_photo_content_type,storefront_photo_size_bytes,storefront_photo_sha256,storefront_photo_original_filename)
                VALUES(?,?,?,?,'SUBMITTED','北京',?,'合成销售',?,'合成门店','合成客户','并发登记合成数据',0,?,?,?,?,CAST(? AS JSON),
                    'fixture/photo','image/jpeg',4,?,'合成照片.jpg')
                """,bin(id),bin(TENANT),bin(UUID.randomUUID()),hash(999),bin(PERSON),bin(STORE),utc(NOW),utc(NOW),utc(NOW),device,audio,hash(998));
        return id;
    }
    private static String hash(int value) {return String.format(Locale.ROOT,"%064x",value);}
    private static byte[] bin(UUID id) {return SalesUuidCodec.encode(id);}
    private static LocalDateTime utc(Instant at) {return LocalDateTime.ofInstant(at,ZoneOffset.UTC);}
}
