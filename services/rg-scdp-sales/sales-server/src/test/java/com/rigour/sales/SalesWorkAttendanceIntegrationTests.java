package com.rigour.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckInCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.CheckOutCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.InterruptionCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationBatchCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationEvidence;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.LocationPointCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.ResumeWorkCommand;
import com.rigour.sales.api.v1.model.SalesWorkApiModels.WorkDayView;
import com.rigour.sales.application.service.SalesWorkAttendanceService;
import com.rigour.sales.application.service.SalesWorkContextService;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 使用隔离MySQL验证阶段2从身份投影到日结候选的真实事务闭环。 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties={
        "rigour.amap.provider-result-cache-enabled=true",
        "rigour.integration.base-url=http://127.0.0.1:1",
        "rigour.crm.base-url=http://127.0.0.1:1",
        "sales.recording.storage-type=filesystem"})
@DirtiesContext
class SalesWorkAttendanceIntegrationTests {

    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4")
                    .withDatabaseName("rigour_sales_work_attendance")
                    .withUsername("sales_work_att_test")
                    .withPassword("rigour_sales_work_attendance_test_password");

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path proofDirectory;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("sales.recording.storage-dir", () -> proofDirectory.toString());
        registry.add("spring.datasource.url", () -> utcJdbcUrl(MYSQL));
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.url", () -> utcJdbcUrl(MYSQL));
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    private final UUID tenantId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final UUID employeeId = UUID.randomUUID();
    private final UUID profileId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();
    private final UUID policyVersionId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID storeId = UUID.randomUUID();
    private final UUID storeProjectionId = UUID.randomUUID();

    @Autowired private JdbcTemplate jdbc;

    @Autowired private SalesWorkAttendanceService attendanceService;
    @Autowired private com.rigour.sales.application.service.SalesTrackAddressService trackAddresses;

    @Autowired private SalesWorkContextService contextService;

    @Autowired private com.rigour.sales.application.service.WorkbenchAdmission admission;

    @BeforeEach
    void seedSalesProjection() {
        Instant now = Instant.now();
        jdbc.update(
                """
                INSERT INTO sales_identity_projection
                    (id, tenant_id, platform_user_id, employee_id, status, effective_from,
                     source_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', UTC_TIMESTAMP(6) - INTERVAL 60 SECOND,
                        1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """,
                bin(UUID.randomUUID()),
                bin(tenantId),
                bin(userId),
                bin(employeeId));
        jdbc.update(
                """
INSERT INTO sales_profile
    (id, tenant_id, employee_id, sales_no, city_org_id, status, effective_from,
     source_version, version, created_at, updated_at)
VALUES (?, ?, ?, 'S-TEST-001', NULL, 'ACTIVE', UTC_TIMESTAMP(6) - INTERVAL 60 SECOND,
        1, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
""",
                bin(profileId),
                bin(tenantId),
                bin(employeeId));
        jdbc.update(
                """
INSERT INTO sales_field_policy
    (id, tenant_id, policy_code, policy_name, status, version, created_at, updated_at)
VALUES (?, ?, 'FIELD-TEST', '测试外勤规则', 'ACTIVE', 1, ?, ?)
""",
                bin(policyId),
                bin(tenantId),
                timestamp(now),
                timestamp(now));
        jdbc.update(
                """
                INSERT INTO sales_field_policy_version
                    (id, tenant_id, policy_id, version_no, publish_status, timezone_id,
                     business_day_cutoff, check_in_window_start, check_in_window_end,
                     check_out_window_start, check_out_window_end, standard_work_minutes,
                     minimum_work_minutes, require_check_out, allow_adjustment,
                     adjustment_deadline_hours, location_enabled, location_interval_minutes,
                     minimum_location_accuracy_meters, offline_upload_deadline_minutes,
                     effective_from, approved_by, approved_at, created_by, created_at)
                VALUES (?, ?, ?, 1, 'PUBLISHED', 'Asia/Shanghai', '04:00:00', NULL, NULL,
                        NULL, NULL, 480, 240, 1, 1, 24, 1, 20, 100.00, 120,
                        ?, ?, ?, ?, ?)
                """,
                bin(policyVersionId),
                bin(tenantId),
                bin(policyId),
                timestamp(now.minusSeconds(60)),
                bin(userId),
                timestamp(now.minusSeconds(60)),
                bin(userId),
                timestamp(now));
        jdbc.update(
                """
                INSERT INTO crm_store_projection
                    (id, tenant_id, customer_id, store_id, customer_name, store_name,
                     store_address, longitude, latitude, store_status, source_version,
                     source_updated_at, projected_at)
                VALUES (?, ?, ?, ?, '测试客户', '测试门店', '测试地址', 120.1000000, 30.2000000,
                        'ACTIVE', 1, ?, ?)
                """,
                bin(storeProjectionId),
                bin(tenantId),
                bin(customerId),
                bin(storeId),
                timestamp(now),
                timestamp(now));
        jdbc.update(
                """
INSERT INTO crm_sales_assignment_projection
    (id, tenant_id, sales_profile_id, customer_id, store_id, assignment_type,
     effective_from, effective_to, status, source_version, source_updated_at, projected_at)
VALUES (?, ?, ?, ?, ?, 'PRIMARY', UTC_TIMESTAMP(6) - INTERVAL 60 SECOND,
        NULL, 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
""",
                bin(UUID.randomUUID()),
                bin(tenantId),
                bin(profileId),
                bin(customerId),
                bin(storeId));
        setCaller();
    }

    @AfterEach
    void clearCaller() throws Exception {
        Method clear = AuthorizationContext.class.getDeclaredMethod("clear");
        clear.setAccessible(true);
        clear.invoke(null);
    }

    @Autowired private com.rigour.sales.infrastructure.persistence.JdbcPunchDeviceReview deviceReview;
    @Autowired private com.rigour.sales.application.port.out.SalesWorkAttendanceRepository punchStore;
    @Autowired private com.rigour.sales.application.service.SalesFieldworkReviewService reviews;
    @Autowired private com.rigour.sales.application.port.out.SalesFieldworkEvidenceRepository deviceEvidence;

    @Autowired private com.rigour.sales.application.port.out.PunchAddressHistory addressHistory;

    @Test void reverseAddressHistoryIsBoundToTheEmployeePointAndActualPunch() {
        var day = UUID.randomUUID();
        var punch = UUID.randomUUID();
        var at = Instant.parse("2026-12-22T03:20:00Z");
        var x = new BigDecimal("120.1000001");
        var y = new BigDecimal("30.2345678");
        punchStore.insertWorkDay(day,tenantId,employeeId,profileId,java.time.LocalDate.of(2026,12,22),"Asia/Shanghai",policyVersionId,at);
        punchStore.insertPunchEvent(punch,tenantId,day,"CHECK_IN",punch.toString(),at,at,x,y,BigDecimal.TEN,null,"ONLINE",policyVersionId,false,null);
        var point = new com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView(
                "CHECK_IN",at,at,x,y,BigDecimal.TEN,"VALID",null,punch,false,false);
        var uncached = new com.rigour.sales.infrastructure.persistence.JdbcPunchAddressHistory(jdbc, false);
        uncached.remember(tenantId,profileId,point,"不可缓存");
        assertThat(addressHistory.previous(tenantId,profileId,point)).isEmpty();
        addressHistory.remember(tenantId, UUID.randomUUID(),point,"错误员工");
        assertThat(addressHistory.previous(tenantId,profileId,point)).isEmpty();
        addressHistory.remember(tenantId,profileId,point,"实际解析结果");
        addressHistory.remember(tenantId,profileId,point,"重复响应");
        assertThat(addressHistory.previous(tenantId,profileId,point)).contains("实际解析结果");
        assertThat(uncached.previous(tenantId,profileId,point)).isEmpty();
        assertThat(addressHistory.previous(UUID.randomUUID(),profileId,point)).isEmpty();
        assertThat(addressHistory.previous(tenantId,UUID.randomUUID(),point)).isEmpty();
        var other = new com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView(
                "CHECK_OUT",at,at.plusSeconds(60),x,y,BigDecimal.TEN,"VALID",null,UUID.randomUUID(),false,false);
        assertThat(addressHistory.previous(tenantId,profileId,other)).contains("实际解析结果");
        var neighbor = new com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView(
                "CHECK_OUT",at,at.plusSeconds(60),new BigDecimal("120.1000002"),y,BigDecimal.TEN,"VALID",null,UUID.randomUUID(),false,false);
        assertThat(addressHistory.previous(tenantId,profileId,neighbor)).isEmpty();
        var prior = new com.rigour.sales.api.v1.model.SalesWorkApiModels.TrackPunchView(
                "CHECK_OUT",at,at.minusSeconds(60),x,y,BigDecimal.TEN,"VALID",null,UUID.randomUUID(),false,false);
        assertThat(addressHistory.previous(tenantId,profileId,prior)).isEmpty();
    }

    private UUID observe(UUID employee, UUID profile, String instance, Instant at) {
        UUID day=UUID.randomUUID(), punch=UUID.randomUUID();
        var date=at.atZone(java.time.ZoneId.of("Asia/Shanghai")).minusHours(4).toLocalDate();
        punchStore.insertWorkDay(day,tenantId,employee,profile,date,"Asia/Shanghai",policyVersionId,at);
        punchStore.insertPunchEvent(punch,tenantId,day,"CHECK_IN",punch.toString(),at,at,null,null,null,
                com.rigour.tenant.iam.api.v1.model.WorkbenchInstallation.punchHash(instance,null),"ONLINE",policyVersionId,false,null);
        return punch;
    }

    private void evaluateDevices() { while(deviceReview.next()) { /* drain committed punches */ } }

    @Test void crossedDeviceCreatesPrivateEvidenceWhileBothPunchesSucceedAndReplayOnce() {
        String phoneOne="app-crm-testphone-001",phoneTwo="app-crm-testphone-002",replacement="app-crm-testphone-003";
        UUID otherProfile=UUID.randomUUID(),otherEmployee=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO sales_profile(id,tenant_id,employee_id,sales_no,status,effective_from,created_at,updated_at)
                VALUES (?,?,?,'S-TEST-002','ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """,bin(otherProfile),bin(tenantId),bin(otherEmployee));
        Instant now=Instant.now();
        observe(employeeId,profileId,phoneOne,now.minusSeconds(259200));
        observe(otherEmployee,otherProfile,phoneTwo,now.minusSeconds(259140));
        evaluateDevices();
        assertThat(deviceEvidence.currentUsual(tenantId,profileId)).isEmpty();
        observe(employeeId,profileId,phoneOne,now.minusSeconds(172800));
        UUID otherAnchor=observe(otherEmployee,otherProfile,phoneTwo,now.minusSeconds(172740));
        evaluateDevices();
        String expected=deviceEvidence.currentUsual(tenantId,profileId).orElseThrow();
        String other=deviceEvidence.currentUsual(tenantId,otherProfile).orElseThrow();
        assertThat(expected).isNotEqualTo(other);
        var fix=new LocationEvidence(BigDecimal.valueOf(116.3),BigDecimal.valueOf(39.9),BigDecimal.TEN,"APP_NATIVE");
        var in=new CheckInCommand("crossed",phoneTwo,now,fix,null,"ONLINE");
        var day=attendanceService.checkIn(in);
        assertThat(day.status()).isEqualTo("ACTIVE");
        assertThat(attendanceService.checkIn(in).id()).isEqualTo(day.id());
        var out=new CheckOutCommand("new-device",now,fix,null,"ONLINE",replacement);
        assertThat(attendanceService.checkOut(day.id(),out).status()).isEqualTo("FINISHED");
        assertThat(attendanceService.checkOut(day.id(),out).id()).isEqualTo(day.id());
        evaluateDevices();
        var events=deviceEvidence.devices(tenantId,profileId,day.id());
        assertThat(events).extracting(e->e.reviewState()).containsExactly("DEVICE_OTHER_OWNER","DEVICE_UNUSUAL");
        assertThat(events.getFirst().expectedNumber()).isEqualTo(expected);
        assertThat(events.getFirst().installationReference()).isEqualTo(other);
        assertThat(deviceEvidence.punch(tenantId,events.getFirst().eventId()).orElseThrow().related()).isEqualTo(otherAnchor);
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE tenant_id=? AND kind LIKE 'DEVICE_%'",tenantId)).isEqualTo(2);
        assertThat(reviews.own(day.businessDate())).isEmpty();
        var id=UUID.fromString(jdbc.queryForObject("SELECT BIN_TO_UUID(id) FROM sales_fieldwork_case WHERE tenant_id=? AND kind='DEVICE_OTHER_OWNER'",String.class,bin(tenantId)));
        assertThatThrownBy(()->reviews.statement(id,new com.rigour.sales.api.v1.model.SalesFieldworkReviewModels.Statement("hidden","说明")))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        assertThatThrownBy(()->deviceReview.confirm(tenantId,profileId,events.getFirst().eventId(),userId,"换机核实",expected))
                .hasMessageContaining("其他常用人");
        deviceReview.confirm(tenantId,profileId,events.get(1).eventId(),userId,"已核实新机",expected);
        deviceReview.confirm(tenantId,profileId,events.get(1).eventId(),userId,"已核实新机",expected);
        assertThat(deviceEvidence.currentUsual(tenantId,profileId)).contains(events.get(1).installationReference());
        assertThat(deviceEvidence.devices(tenantId,profileId,day.id()).get(1).expectedNumber()).isEqualTo(expected);
        assertThat(deviceEvidence.punch(UUID.randomUUID(),events.getFirst().eventId())).isEmpty();
    }

    @Test void unboundAccountsSharingAnInstallationOnTheSameDayAreFlagged() {
        UUID otherProfile=UUID.randomUUID(),otherEmployee=UUID.randomUUID();
        jdbc.update("""
                INSERT INTO sales_profile(id,tenant_id,employee_id,sales_no,status,effective_from,created_at,updated_at)
                VALUES (?,?,?,'S-SHARED','ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """,bin(otherProfile),bin(tenantId),bin(otherEmployee));
        Instant at=Instant.parse("2026-11-30T05:00:00Z");
        String shared="app-crm-testphone-shared";
        UUID first=observe(otherEmployee,otherProfile,shared,at);
        UUID second=observe(employeeId,profileId,shared,at.plusSeconds(10));
        evaluateDevices();
        var row=deviceEvidence.punch(tenantId,second).orElseThrow();
        assertThat(row.related()).isEqualTo(first);
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE tenant_id=? AND kind='DEVICE_SHARED'",tenantId)).isOne();
        observe(employeeId,profileId,shared,at.plusSeconds(86400));
        evaluateDevices();
        assertThat(deviceEvidence.currentUsual(tenantId,profileId)).isEmpty();
        assertThat(deviceEvidence.currentUsual(tenantId,otherProfile)).isEmpty();
    }

    @Test
    void confirmedRevocationBlocksAdmissionUntilRecoveryAndLateReplayKeepsOriginalTimes() {
        var at = Instant.now();
        var point = new LocationEvidence(new java.math.BigDecimal("120.1"),new java.math.BigDecimal("30.2"),
                java.math.BigDecimal.TEN,"APP_NATIVE");
        var day = attendanceService.checkIn(new CheckInCommand("permission-in","test-device",at,point,null,"ONLINE"));
        var observed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var open = new InterruptionCommand("denied-1","LOCATION_PERMISSION_REVOKED",observed,null,null,null,
                day.locationSessionId(),"episode-1");
        attendanceService.reportInterruption(day.id(),open);
        attendanceService.reportInterruption(day.id(),open);
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE kind='LOCATION_PERMISSION_REVOKED' AND tenant_id=?",tenantId)).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE ended_at IS NULL AND tenant_id=?",tenantId)).isOne();
        var profile = new com.rigour.sales.application.port.out.SalesWorkQueryRepository.SalesProfile(profileId, employeeId, "S-TEST-001", null, "ACTIVE", null, null);
        assertThatThrownBy(() -> admission.checkAction(tenantId, profile)).hasMessageContaining("权限已中断");
        var recovered = observed.plusMillis(1);
        var close = new InterruptionCommand("restored-1","LOCATION_PERMISSION_REVOKED",observed,recovered,null,null,
                day.locationSessionId(),"episode-1");
        attendanceService.reportInterruption(day.id(),close);
        var checkout = new CheckOutCommand("permission-out",observed,point,null,"ONLINE");
        assertThat(attendanceService.checkOut(day.id(),checkout).status()).isEqualTo("FINISHED");
        attendanceService.reportInterruption(day.id(),close);
        // An offline phone can deliver an observation made in this session after checkout.
        var late = new InterruptionCommand("delayed-2","LOCATION_SERVICE_DISABLED",observed,observed,null,null,
                day.locationSessionId(),"episode-2");
        attendanceService.reportInterruption(day.id(),late);
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE tenant_id=?",tenantId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(evidence_json,'$.recoveredAt')) FROM sales_fieldwork_case WHERE tenant_id=? AND kind='LOCATION_PERMISSION_REVOKED'",String.class,bin(tenantId)))
                .isEqualTo(recovered.toString());
        assertThat(count("SELECT COUNT(*) FROM sales_location_point WHERE tenant_id=?",tenantId)).isZero();
    }

    @Test
    void foregroundOnlyAuthorizationCreatesItsOwnCaseAndAllowsRecoveryAndReconcile() {
        var point = new LocationEvidence(new java.math.BigDecimal("120.1"),new java.math.BigDecimal("30.2"),java.math.BigDecimal.TEN,"APP_NATIVE");
        var day = attendanceService.checkIn(new CheckInCommand("foreground-in","test-device",Instant.now(),point,null,"ONLINE"));
        var observed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var limited = new InterruptionCommand("foreground-1","LOCATION_FOREGROUND_ONLY",observed,null,null,null,day.locationSessionId(),"scope-1");
        attendanceService.reportInterruption(day.id(),limited);
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE kind='LOCATION_FOREGROUND_ONLY' AND tenant_id=?",tenantId)).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE kind='LOCATION_PERMISSION_REVOKED' AND tenant_id=?",tenantId)).isZero();
        var profile = new com.rigour.sales.application.port.out.SalesWorkQueryRepository.SalesProfile(profileId, employeeId, "S-TEST-001", null, "ACTIVE", null, null);
        assertThatThrownBy(() -> admission.checkAction(tenantId, profile)).hasMessageContaining("权限已中断");
        // Reconcile recovery closes open interruption by type without creating a new interruption row.
        attendanceService.reportInterruption(day.id(),new InterruptionCommand("scope-reconcile","LOCATION_FOREGROUND_ONLY",observed,
                Instant.now(),null,null,day.locationSessionId(),"reconcile:scope-1"));
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE tenant_id=?",tenantId)).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE ended_at IS NULL AND tenant_id=?",tenantId)).isZero();
        var checkout = new CheckOutCommand("foreground-out",observed,point,null,"ONLINE");
        assertThat(attendanceService.checkOut(day.id(),checkout).status()).isEqualTo("FINISHED");
    }

    @Test
    void openPermissionInterruptionDoesNotBlockCheckoutAndAcceptedTrackRecoversLocationOutage() {
        var at = Instant.now();
        var point = new LocationEvidence(new BigDecimal("120.1"), new BigDecimal("30.2"), BigDecimal.TEN, "APP_NATIVE");
        var day = attendanceService.checkIn(new CheckInCommand("outage-in", "test-device", at, point, null, "ONLINE"));
        var observed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        attendanceService.reportInterruption(day.id(), new InterruptionCommand("disabled-1", "LOCATION_SERVICE_DISABLED",
                observed, null, null, null, day.locationSessionId(), "ep-disabled"));
        var recoveredAt = observed.plusMillis(20);
        var batch = new LocationBatchCommand("track-recover-1", List.of(
                new LocationPointCommand("pt-recover-1", new BigDecimal("120.1"), new BigDecimal("30.2"),
                        BigDecimal.TEN, recoveredAt, "APP_GPS")), day.locationSessionId());
        assertThat(attendanceService.uploadLocationPoints(day.id(), batch).acceptedCount()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE ended_at IS NULL AND tenant_id=?", tenantId)).isZero();
        // Even if another interruption remains open, checkOut is never deadlocked.
        attendanceService.reportInterruption(day.id(), new InterruptionCommand("mic-1", "MICROPHONE_PERMISSION_DENIED",
                recoveredAt.plusMillis(10), null, null, null, day.locationSessionId(), "ep-mic"));
        assertThat(count("SELECT COUNT(*) FROM sales_work_interruption WHERE ended_at IS NULL AND tenant_id=?", tenantId)).isOne();
        assertThat(attendanceService.checkOut(day.id(), new CheckOutCommand("outage-out", recoveredAt.plusMillis(20), point, null, "ONLINE")).status())
                .isEqualTo("FINISHED");
        assertThat(count("SELECT COUNT(*) FROM sales_fieldwork_case WHERE kind='MICROPHONE_PERMISSION_DENIED' AND tenant_id=?", tenantId)).isOne();
    }

    @Test
    void requiredPhotosAndPunchesSurviveUnavailableMapAndStoreServices() throws Exception {
        jdbc.update("UPDATE sales_field_policy SET check_in_photo_required=1, check_out_photo_required=1 WHERE id=?", bin(policyId));
        var point = new LocationEvidence(new BigDecimal("120.1"), new BigDecimal("30.2"), BigDecimal.TEN, "APP_NATIVE");
        var now = Instant.now();
        var start = new CheckInCommand("photo-start", "test-device", now, point, null, "ONLINE");
        var end = new CheckOutCommand("photo-end", now, point, null, "ONLINE");
        var image = new java.awt.image.BufferedImage(640, 480, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var data = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", data);
        var photo = new org.springframework.mock.web.MockMultipartFile("photo", "test.png", "image/png", data.toByteArray());

        assertThatThrownBy(() -> attendanceService.checkIn(start)).isInstanceOf(BusinessException.class);
        var day = attendanceService.checkIn(start, photo);
        assertThat(attendanceService.checkIn(start, photo).id()).isEqualTo(day.id());
        assertThatThrownBy(() -> attendanceService.checkOut(day.id(), end)).isInstanceOf(BusinessException.class);
        assertThat(attendanceService.checkOut(day.id(), end, photo).status()).isEqualTo("FINISHED");
        assertThat(attendanceService.checkOut(day.id(), end, photo).id()).isEqualTo(day.id());
        var objects = jdbc.queryForList("""
                SELECT photo_object_key FROM sales_punch_event
                WHERE tenant_id=? AND work_day_id=? AND photo_required=1
                  AND longitude=120.1 AND latitude=30.2 AND accuracy_meters=10
                """, String.class, bin(tenantId), bin(day.id()));
        assertThat(objects).hasSize(2).doesNotHaveDuplicates();
        for (var file : objects) assertThat(java.nio.file.Files.readAllBytes(proofDirectory.resolve(file))).isEqualTo(photo.getBytes());
        assertThat(trackAddresses.ownPunchAddresses(day.businessDate())).hasSize(2).allSatisfy(address -> {
            assertThat(address.status()).isEqualTo("UNAVAILABLE");
            assertThat(address.address()).isEmpty();
            assertThat(address.punchId()).isNotNull();
        });
    }

    @Test
    void allPunchesEnforcePositionAccuracyAndOnlyConfirmedActionsHaveReceipts() {
        jdbc.update("UPDATE sales_field_policy_version SET allow_resume=1 WHERE id=?", bin(policyVersionId));
        var now = Instant.now();
        var atLimit = new LocationEvidence(BigDecimal.valueOf(120), BigDecimal.valueOf(30), BigDecimal.valueOf(100), "GPS");
        var outside = new LocationEvidence(atLimit.longitude(), atLimit.latitude(), new BigDecimal("100.01"), "GPS");
        var unknown = new LocationEvidence(atLimit.longitude(), atLimit.latitude(), null, "GPS");
        var zero = new LocationEvidence(atLimit.longitude(), atLimit.latitude(), BigDecimal.ZERO, "GPS");
        for (var invalid : List.of(outside, unknown, zero)) {
            assertThatThrownBy(() -> attendanceService.checkIn(new CheckInCommand("start", "app", now, invalid, null, "ONLINE")))
                    .isInstanceOfSatisfying(BusinessException.class, e ->
                            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT));
        }
        var start = new CheckInCommand("start", "app", now, atLimit, null, "ONLINE");
        var day = attendanceService.checkIn(start);
        assertThatThrownBy(() -> attendanceService.checkOut(day.id(), new CheckOutCommand("end", now, outside, null, "ONLINE")))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT));
        assertThat(attendanceService.checkOut(day.id(), new CheckOutCommand("end", now, atLimit, null, "ONLINE")).status())
                .isEqualTo("FINISHED");
        assertThatThrownBy(() -> attendanceService.resumeWork(day.id(), new ResumeWorkCommand("resume", "app", now, outside, null, "ONLINE", "继续作业")))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.LOCATION_ACCURACY_INSUFFICIENT));
        assertThat(attendanceService.resumeWork(day.id(), new ResumeWorkCommand("resume", "app", now, atLimit, null, "ONLINE", "继续作业")).status())
                .isEqualTo("ACTIVE");
        assertThat(attendanceService.checkIn(start).id()).isEqualTo(day.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_punch_event WHERE work_day_id=?",
                Integer.class, bin(day.id()))).isEqualTo(3);
    }

    @Test
    void contextTargetsAndAttendanceFactsAreRealAndIdempotent() {
        assertThat(contextService.context().salesProfileId()).isEqualTo(profileId);
        assertThat(contextService.visitTargets(null, 1, 20).total()).isEqualTo(1);

        Instant clientTime = Instant.now();
        LocationEvidence location =
                new LocationEvidence(
                        new java.math.BigDecimal("120.1000000"),
                        new java.math.BigDecimal("30.2000000"),
                        new java.math.BigDecimal("15"),
                        "FEISHU");
        CheckInCommand checkIn =
                new CheckInCommand("check-in-1", "client-1", clientTime, location, null, "ONLINE");
        WorkDayView active = attendanceService.checkIn(checkIn);
        assertThat(active.status()).isEqualTo("ACTIVE");
        assertThat(active.fieldPolicyVersionId()).isEqualTo(policyVersionId);

        WorkDayView replayedCheckIn = attendanceService.checkIn(checkIn);
        assertThat(replayedCheckIn.id()).isEqualTo(active.id());

        LocationBatchCommand points =
                new LocationBatchCommand(
                        "location-1",
                        List.of(
                                new LocationPointCommand(
                                        "device-point-1",
                                        new java.math.BigDecimal("120.1001000"),
                                        new java.math.BigDecimal("30.2001000"),
                                        new java.math.BigDecimal("12"),
                                        Instant.now(),
                                        "FEISHU"),
                                new LocationPointCommand(
                                        "device-point-2",
                                        new java.math.BigDecimal("120.1002000"),
                                        new java.math.BigDecimal("30.2002000"),
                                        new java.math.BigDecimal("18"),
                                        Instant.now(),
                                        "FEISHU")), active.locationSessionId());
        var locationResult = attendanceService.uploadLocationPoints(active.id(), points);
        assertThat(locationResult.acceptedCount()).isEqualTo(2);
        assertThat(attendanceService.uploadLocationPoints(active.id(), points).acceptedCount())
                .isEqualTo(2);

        WorkDayView interrupted =
                attendanceService.reportInterruption(
                        active.id(),
                        new InterruptionCommand(
                                "interruption-1",
                                "PAGE_HIDDEN",
                                clientTime,
                                clientTime.plusSeconds(5),
                                null,
                                "测试中断"));
        assertThat(interrupted.interruptionCount()).isEqualTo(1);

        CheckOutCommand checkOut =
                new CheckOutCommand(
                        "check-out-1", clientTime.plusSeconds(3600), location, null, "ONLINE");
        WorkDayView finished = attendanceService.checkOut(active.id(), checkOut);
        assertThat(finished.status()).isEqualTo("FINISHED");
        assertThat(finished.locationPointCount()).isEqualTo(2);
        assertThat(finished.interruptionCount()).isEqualTo(1);
        assertThat(finished.verifiedWorkMinutes()).isGreaterThanOrEqualTo(0);
        assertThat(attendanceService.checkOut(active.id(), checkOut).id()).isEqualTo(active.id());

        assertThat(count("SELECT COUNT(*) FROM sales_punch_event WHERE tenant_id=?", tenantId))
                .isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM sales_location_point WHERE tenant_id=?", tenantId))
                .isEqualTo(2);
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM sales_work_interruption WHERE tenant_id=?",
                                tenantId))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM sales_work_day_summary WHERE tenant_id=?", tenantId))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM sales_outbox_event WHERE tenant_id=?", tenantId))
                .isEqualTo(4);
        assertThat(count("SELECT COUNT(*) FROM sales_audit_log WHERE tenant_id=?", tenantId))
                .isEqualTo(4);
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM sales_idempotency_record WHERE tenant_id=?",
                                tenantId))
                .isEqualTo(4);
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM sales_location_session WHERE tenant_id=? AND"
                                        + " status='CLOSED'",
                                tenantId))
                .isEqualTo(1);
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM sales_work_day WHERE tenant_id=? AND"
                                        + " status='FINISHED'",
                                tenantId))
                .isEqualTo(1);

        CheckInCommand changedReplay =
                new CheckInCommand(
                        "check-in-1",
                        "client-1",
                        clientTime,
                        new LocationEvidence(
                                new java.math.BigDecimal("120.1000010"),
                                new java.math.BigDecimal("30.2000000"),
                                new java.math.BigDecimal("15"),
                                "FEISHU"),
                        null,
                        "ONLINE");
        assertThatThrownBy(() -> attendanceService.checkIn(changedReplay))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error ->
                                assertThat(error.getErrorCode())
                                        .isEqualTo(ErrorCode.SALES_IDEMPOTENCY_CONFLICT));
        LocationBatchCommand afterCheckout = new LocationBatchCommand("location-after-checkout", points.points(), active.locationSessionId());
        assertThat(attendanceService.uploadLocationPoints(active.id(), afterCheckout).acceptedCount()).isZero();
        assertThatThrownBy(() -> attendanceService.uploadLocationPoints(active.id(), new LocationBatchCommand("missing-session", points.points(), null)))
                .hasMessageContaining("定位会话不能为空");
    }

    @Test void simultaneousCheckInsAndTrackBatchesReturnTheCommittedResultToEveryRetry() throws Exception {
        var at=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var point=new LocationEvidence(new java.math.BigDecimal("120.1"),new java.math.BigDecimal("30.2"),
                java.math.BigDecimal.TEN,"APP_NATIVE");
        var arrival=new CheckInCommand("concurrent-punch","device",at,point,null,"ONLINE");
        var days=concurrently(()->attendanceService.checkIn(arrival));
        var day=days.getFirst();
        assertThat(days).allSatisfy(r->assertThat(r.id()).isEqualTo(day.id()));
        var batch=new LocationBatchCommand("concurrent-locations",List.of(new LocationPointCommand(
                "sample-1",point.longitude(),point.latitude(),point.accuracyMeters(),Instant.now(),point.source())),day.locationSessionId());
        assertThat(concurrently(()->attendanceService.uploadLocationPoints(day.id(),batch)))
                .allSatisfy(r->assertThat(r.acceptedCount()).isEqualTo(1));
        assertThat(count("SELECT COUNT(*) FROM sales_work_day WHERE tenant_id=?",tenantId)).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_punch_event WHERE tenant_id=?",tenantId)).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_location_point WHERE tenant_id=?",tenantId)).isOne();
    }

    @Autowired private com.rigour.sales.infrastructure.persistence.JdbcSalesIdempotencyStore idempotency;

    @Test void tenantKeyBelongsToItsActorAndOperationUntilItExpires() throws Exception {
        var ttl=java.time.Duration.ofHours(1);
        var other=UUID.randomUUID();
        assertThat(idempotency.reserveCommand(tenantId,userId,"CHECK_IN","shared","hash",ttl).status().name()).isEqualTo("RESERVED");
        var key=new com.rigour.shared.idempotency.IdempotencyKey(tenantId.toString(),"CHECK_IN","shared");
        var wrongKey=new com.rigour.shared.idempotency.IdempotencyKey(tenantId.toString(),"CHECK_OUT","shared");
        idempotency.complete(wrongKey,"unrelated");
        idempotency.release(wrongKey);
        assertThat(idempotency.find(wrongKey)).isEmpty();
        assertThat(idempotency.reserveCommand(tenantId,userId,"CHECK_IN","shared","hash",ttl).status().name()).isEqualTo("IN_PROGRESS");
        idempotency.complete(key,"original");
        assertThat(idempotency.reserveCommand(tenantId,userId,"CHECK_IN","shared","hash",ttl).reference()).isEqualTo("original");
        assertThat(idempotency.reserveCommand(tenantId,other,"CHECK_IN","shared","hash",ttl).status().name()).isEqualTo("CONFLICT");
        assertThat(idempotency.reserveCommand(tenantId,userId,"CHECK_OUT","shared","hash",ttl).status().name()).isEqualTo("CONFLICT");
        jdbc.update("UPDATE sales_idempotency_record SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE tenant_id=? AND idempotency_key='shared'",bin(tenantId));
        var claims=concurrently(()->idempotency.reserveCommand(tenantId,other,"CHECK_OUT","shared","new-hash",ttl));
        assertThat(claims.stream().filter(c->c.status().name().equals("RESERVED")).count()).isOne();
        assertThat(claims).allSatisfy(c->assertThat(c.status().name()).isIn("RESERVED","IN_PROGRESS"));
    }

    private <T> List<T> concurrently(java.util.concurrent.Callable<T> action) throws Exception {
        int clients=8;
        var gate=new java.util.concurrent.CyclicBarrier(clients);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(clients)){
            var futures=new java.util.ArrayList<java.util.concurrent.Future<T>>();
            for(int i=0;i<clients;i++)futures.add(pool.submit(()->{
                setCaller();
                try{gate.await(10,java.util.concurrent.TimeUnit.SECONDS);return action.call();}
                finally{clearCaller();}
            }));
            var results=new java.util.ArrayList<T>();
            for(var future:futures)results.add(future.get(30,java.util.concurrent.TimeUnit.SECONDS));
            return results;
        }
    }

    private void setCaller() {
        try {
            CallerIdentity caller =
                    new CallerIdentity(
                            "TENANT",
                            userId,
                            tenantId,
                            userId,
                            null,
                            UUID.randomUUID(),
                            1,
                            1,
                            1,
                            Set.of("SALES"),
                            Set.of(
                                    "sales:context:read",
                                    "sales:visit-target:read",
                                    "sales:work-day:write",
                                    "sales:track:own:read",
                                    "sales:location:write"));
            Method set = AuthorizationContext.class.getDeclaredMethod("set", CallerIdentity.class);
            set.setAccessible(true);
            set.invoke(null, caller);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("无法设置测试调用人", error);
        }
    }

    private int count(String sql, UUID tenant) {
        Integer count = jdbc.queryForObject(sql, Integer.class, bin(tenant));
        return count == null ? 0 : count;
    }

    private static Timestamp timestamp(Instant value) {
        return Timestamp.from(value);
    }

    private static byte[] bin(UUID value) {
        return ByteBuffer.allocate(16)
                .putLong(value.getMostSignificantBits())
                .putLong(value.getLeastSignificantBits())
                .array();
    }

    private static String utcJdbcUrl(MySQLContainer container) {
        return container.getJdbcUrl()
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }
}
