package com.rigour.sales;

import static com.rigour.shared.context.RequestHeaders.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.rigour.sales.api.v1.SalesWorkDiagnosticApi;
import com.rigour.sales.application.service.SalesWorkDiagnosticService;
import com.rigour.shared.context.TrustedContextSigner;
import java.net.URI;
import java.net.http.*;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1","rigour.sales.crm-delivery.enabled=false"})
@DirtiesContext
class SalesWorkDiagnosticIntegrationTests {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry props) {
        var url = mysql.getJdbcUrl() + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
        props.add("spring.datasource.url", () -> url);
        props.add("spring.datasource.driver-class-name", mysql::getDriverClassName);
        props.add("spring.datasource.username", mysql::getUsername);
        props.add("spring.datasource.password", mysql::getPassword);
        props.add("spring.flyway.enabled", () -> true);
        props.add("spring.flyway.url", () -> url);
        props.add("spring.flyway.user", mysql::getUsername);
        props.add("spring.flyway.password", mysql::getPassword);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        props.add("rigour.context.trust.keys-base64.v1", () -> Base64.getEncoder().encodeToString(key));
    }

    @Autowired JdbcTemplate db;
    @Autowired SalesWorkDiagnosticService service;
    @Autowired TrustedContextSigner signer;
    @Value("${local.server.port}") int port;
    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper json = new ObjectMapper();
    final UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID();

    private HttpResponse<String> post(Object batch, UUID tenantId, UUID user, boolean allowed) throws Exception {
        var url = URI.create("http://127.0.0.1:" + port + SalesWorkDiagnosticApi.PATH);
        var req = HttpRequest.newBuilder(url).header("Content-Type", "application/json").timeout(Duration.ofSeconds(15));
        if (user != null) {
            var headers = new HashMap<>(Map.of(
                    PRINCIPAL_SCOPE, "TENANT", PRINCIPAL_ID, user.toString(), TENANT_ID, tenantId.toString(),
                    USER_ID, user.toString(), SESSION_ID, user.toString(), SESSION_VERSION, "1",
                    USER_SECURITY_VERSION, "1", TENANT_POLICY_VERSION, "1", ROLES, "SALES",
                    PERMISSIONS, allowed ? "sales:context:read" : "order:read"));
            var sig = signer.sign("POST", url.getPath(), null, headers);
            headers.put(CONTEXT_KEY_ID, sig.keyId());
            headers.put(CONTEXT_TIMESTAMP, sig.timestamp());
            headers.put(CONTEXT_SIGNATURE, sig.signature());
            headers.forEach(req::header);
        }
        return http.send(req.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(batch))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private Map<String,Object> event() {
        return new HashMap<>(Map.of("eventId", UUID.randomUUID().toString(), "platform", "IOS", "build", 228,
                "occurredAt", Instant.now().minusSeconds(60).toString(), "action", "VISIT_ARRIVED", "stage", "FAILED",
                "reason", "OUTSIDE_RADIUS", "storeId", "123", "operationId", "crm-a123-abc"));
    }

    private int size() {
        return db.queryForObject("SELECT COUNT(*) FROM sales_work_diagnostic_event WHERE tenant_id=UUID_TO_BIN(?)",
                Integer.class, tenant.toString());
    }

    @Test void beforeCheckinDiagnosticsSurviveOfflineReplayAndRemainScopedToTheSignedAccount() throws Exception {
        Map<String,Object> event = event();
        var requested = Instant.now().minusSeconds(65).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        event.put("requestedAt", requested.toString());
        event.put("sampledAt", requested.plusSeconds(4).toString());
        event.put("accuracyMeters", 17);
        event.put("distanceMeters", 149);
        event.put("serviceCode", "CRM_STORE_VISIT_OUTSIDE_RADIUS");
        event.put("requestId", UUID.randomUUID().toString());
        event.put("httpStatus", 409);
        var batch = Map.of("events", List.of(event));
        var result = post(batch, tenant, actor, true);
        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
        assertThat(json.readTree(result.body()).path("data").path("acceptedEventIds").get(0).asString())
                .isEqualTo(event.get("eventId"));
        assertThat(post(batch, tenant, actor, true).statusCode()).isEqualTo(200);
        var row = db.queryForMap("SELECT BIN_TO_UUID(actor_id) actor,accuracy_meters,distance_meters,requested_at,sampled_at,occurred_at,received_at FROM sales_work_diagnostic_event WHERE tenant_id=UUID_TO_BIN(?)",
                tenant.toString());
        assertThat(row.get("actor")).isEqualTo(actor.toString());
        assertThat(row.get("accuracy_meters")).isEqualTo(17L);
        assertThat(row.get("distance_meters")).isEqualTo(149L);
        assertThat(row.get("requested_at")).isEqualTo(LocalDateTime.ofInstant(requested, ZoneOffset.UTC));
        assertThat(db.queryForObject("SELECT requested_at<sampled_at AND occurred_at<received_at FROM sales_work_diagnostic_event WHERE tenant_id=UUID_TO_BIN(?)", Boolean.class, tenant.toString())).isTrue();
        assertThat(post(batch, UUID.randomUUID(), actor, true).statusCode()).isEqualTo(200);
        assertThat(size()).isEqualTo(1);
        assertThat(post(batch, tenant, UUID.randomUUID(), true).statusCode()).isEqualTo(200);
        assertThat(size()).isEqualTo(2);
    }

    @Test void rejectedSampleRetainsItsOriginalTimestampAndDistinguishesMissingStoreCoordinates() throws Exception {
        var stale = event();
        var requested = Instant.now().minusSeconds(10);
        stale.put("requestedAt", requested.toString());
        stale.put("sampledAt", requested.minusSeconds(600).toString());
        stale.put("stage", "FIX_REJECTED");
        stale.put("reason", "STALE_FIX");
        var noStorePosition = event();
        noStorePosition.put("action", "VISIT_DISTANCE");
        noStorePosition.put("reason", "STORE_COORDINATES_MISSING");
        assertThat(post(Map.of("events", List.of(stale, noStorePosition)), tenant, actor, true).statusCode()).isEqualTo(200);
        assertThat(db.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND,sampled_at,requested_at) FROM sales_work_diagnostic_event
                WHERE tenant_id=UUID_TO_BIN(?) AND actor_id=UUID_TO_BIN(?) AND reason='STALE_FIX'
                """, Long.class, tenant.toString(), actor.toString())).isEqualTo(600L);
        assertThat(size()).isEqualTo(2);
    }

    @Test void signedPermissionRequiredAndReadSideHasNoOpenRoute() throws Exception {
        var batch = Map.of("events", List.of(event()));
        assertThat(post(batch, tenant, actor, false).statusCode()).isEqualTo(403);
        assertThat(post(batch, tenant, null, false).statusCode()).isIn(401,403);
        var url = URI.create("http://127.0.0.1:" + port + SalesWorkDiagnosticApi.PATH);
        assertThat(http.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode())
                .isIn(401,403,405);
        assertThat(size()).isZero();
    }

    @Test void invalidOrUnstructuredEventsAreRejectedAtomically() throws Exception {
        var good = event();
        for (var invalid : List.of(Map.entry("action", "some body text"), Map.entry("reason", "raw error"),
                Map.entry("occurredAt", Instant.now().minus(Duration.ofDays(9)).toString()),
                Map.entry("occurredAt", Instant.now().plus(Duration.ofMinutes(15)).toString()),
                Map.entry("requestId", "credentials cannot be retained"), Map.entry("operationId", "unfiltered id"),
                Map.entry("serviceCode","an upstream body"), Map.entry("latitude", "30.123"))) {
            var bad = event();
            bad.put(invalid.getKey(), invalid.getValue());
            var response = post(Map.of("events", List.of(good, bad)), tenant, actor, true);
            assertThat(response.statusCode()).as(invalid.getKey()).isEqualTo(400);
        }
        assertThat(post(Map.of("events", Collections.nCopies(33, good)), tenant, actor, true).statusCode()).isEqualTo(400);
        assertThat(post(Map.of("events", List.of(good, good)), tenant, actor, true).statusCode()).isEqualTo(400);
        assertThat(post(Map.of("events", List.of(good), "tenantId", UUID.randomUUID()), tenant, actor, true).statusCode()).isEqualTo(400);
        assertThat(size()).isZero();
    }

    @Test void concurrentRetriesOfOverlappingBatchesRetainExactlyOneRowPerEvent() throws Exception {
        var a = event();
        var b = event();
        var barrier = new CyclicBarrier(8);
        try (var threads = Executors.newFixedThreadPool(8)) {
            var calls = new ArrayList<Callable<Integer>>();
            for (int i = 0; i < 8; i++) {
                var batch = Map.of("events", i % 2 == 0 ? List.of(a, b) : List.of(b, a));
                calls.add(() -> { barrier.await(5, TimeUnit.SECONDS); return post(batch, tenant, actor, true).statusCode(); });
            }
            for (var f : threads.invokeAll(calls)) assertThat(f.get()).isEqualTo(200);
        }
        assertThat(size()).isEqualTo(2);
    }

    @Test void heartbeatUsesTheWorkdayEmployeeAndLatestDeviceTime() throws Exception {
        var employee = UUID.randomUUID();
        var legacyProfile = UUID.randomUUID();
        var hrProfile = UUID.randomUUID();
        var day = UUID.randomUUID();
        db.update("""
                INSERT INTO sales_profile (id,tenant_id,employee_id,sales_no,status,effective_from,created_at,updated_at)
                VALUES (UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'legacy-heartbeat','ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, legacyProfile.toString(), tenant.toString(), employee.toString());
        db.update("""
                INSERT INTO sales_profile (id,tenant_id,platform_user_id,hr_employee_id,hr_employee_code,sales_no,status,effective_from,created_at,updated_at)
                VALUES (UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),99,'H99','hr-heartbeat','ACTIVE',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, hrProfile.toString(), tenant.toString(), actor.toString());
        var segment = UUID.randomUUID();
        db.update("""
                INSERT INTO sales_identity_projection
                (id, tenant_id, platform_user_id, employee_id, status, effective_from, source_version, created_at, updated_at)
                VALUES (UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),'ACTIVE',
                        UTC_TIMESTAMP()-INTERVAL 1 DAY,1,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """, UUID.randomUUID().toString(), tenant.toString(), actor.toString(), employee.toString());
        var row = event();
        row.put("action", "TRACK_HEARTBEAT"); row.put("stage", "SUCCEEDED"); row.remove("reason");
        row.put("workDayId", day.toString()); row.put("operationId", segment.toString());
        row.put("sampledAt", Instant.now().minusSeconds(90).toString()); row.put("count", 3);
        assertThat(post(Map.of("events", List.of(row)),tenant,actor,true).statusCode()).isEqualTo(200);
        row.put("eventId", UUID.randomUUID().toString()); row.put("count", 18);
        row.put("occurredAt", Instant.now().minusSeconds(300).toString());
        assertThat(post(Map.of("events", List.of(row)),tenant,actor,true).statusCode()).isEqualTo(200);
        var repository = new com.rigour.sales.infrastructure.persistence.JdbcSalesWorkAttendanceRepository(db);
        var pulse = repository.latestTrackHeartbeat(tenant, day, hrProfile, segment).orElseThrow();
        assertThat(repository.latestTrackHeartbeat(tenant, day, legacyProfile, segment)).contains(pulse);
        assertThat(pulse.pendingPoints()).isEqualTo(3);
        assertThat(pulse.sampledAt()).isBefore(pulse.observedAt());
        assertThat(pulse.observedAt()).isBefore(pulse.receivedAt());
        assertThat(repository.latestTrackHeartbeat(tenant, day, UUID.randomUUID(), segment)).isEmpty();
        assertThat(repository.latestTrackHeartbeat(tenant, day, hrProfile, UUID.randomUUID())).isEmpty();
    }

    @Test void expiryUsesServerReceiptTimeAndPreservesRecentEvents() throws Exception {
        var expired = event();
        assertThat(post(Map.of("events", List.of(expired,event())), tenant, actor, true).statusCode()).isEqualTo(200);
        db.update("UPDATE sales_work_diagnostic_event SET received_at=UTC_TIMESTAMP(3)-INTERVAL 31 DAY WHERE tenant_id=UUID_TO_BIN(?) AND event_id=UUID_TO_BIN(?)",
                tenant.toString(), expired.get("eventId"));
        service.prune();
        assertThat(size()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM sales_work_diagnostic_event WHERE tenant_id=UUID_TO_BIN(?) AND event_id=UUID_TO_BIN(?)",
                Integer.class, tenant.toString(), expired.get("eventId"))).isZero();
    }
}
