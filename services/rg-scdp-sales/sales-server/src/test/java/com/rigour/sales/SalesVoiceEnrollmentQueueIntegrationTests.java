package com.rigour.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.rigour.sales.api.SalesVoiceProfileController;
import com.rigour.sales.api.v1.SalesVoiceProfileApi;
import com.rigour.sales.application.port.out.SalesAudioAiClient.AiClientException;
import com.rigour.sales.application.port.out.SalesEmployeeIdentitySource;
import com.rigour.sales.application.service.SalesEmployeeProfileService;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentClient;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentQueue;
import com.rigour.sales.application.port.out.SalesVoiceProfileRepository;
import com.rigour.sales.application.service.SalesVoiceEnrollmentWorker;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties="rigour.sales.fieldwork.voice-enrollment-enabled=true")
@DirtiesContext
class SalesVoiceEnrollmentQueueIntegrationTests {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> MYSQL.getJdbcUrl() + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired SalesVoiceEnrollmentQueue queue;
    @Autowired SalesVoiceProfileRepository profiles;
    @Autowired JdbcTemplate jdbc;
    @Autowired SalesVoiceProfileController controller;
    @Autowired SalesEmployeeProfileService employees;
    @MockitoBean SalesEmployeeIdentitySource identity;
    @MockitoBean com.rigour.sales.infrastructure.integration.HttpFunasrSpeechTranscriber inference;
    @MockitoBean SalesVoiceEnrollmentWorker scheduledWorker; // Tests control each lease and its clock.
    private final UUID tenant = UUID.randomUUID(), profile = UUID.randomUUID(), actor = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-12-05T00:00:00Z");
    private final byte[] audio = {9, 8, 7};

    @Test void concurrentSubmissionAndLostResponseReplayProduceOneRegistration() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> {barrier.await(5, TimeUnit.SECONDS); return submit("same");});
            var second = threads.submit(() -> {barrier.await(5, TimeUnit.SECONDS); return submit("same");});
            assertThat(first.get().status()).isEqualTo("QUEUED");
            assertThat(second.get().status()).isEqualTo("QUEUED");
        }
        assertThatThrownBy(() -> queue.submit(tenant, profile, actor, "测试", 0, "other-device", new byte[]{2}, now))
                .isInstanceOf(StateConflictException.class).hasMessageContaining("正在处理");
        assertThat(queue.latest(tenant, profile).requestId()).isEqualTo("same");
        assertThat(queue.latest(UUID.randomUUID(), profile).status()).isEqualTo("NONE");
        assertThat(queue.latest(tenant, UUID.randomUUID()).status()).isEqualTo("NONE");
        assertThatThrownBy(() -> queue.submit(tenant, profile, actor, "测试", 0, "same", new byte[]{4}, now))
                .isInstanceOf(StateConflictException.class);
        var calls = new AtomicInteger();
        SalesVoiceEnrollmentClient provider = bytes -> {
            assertThat(bytes).containsExactly(audio);
            assertThat(queue.latest(tenant, profile).status()).isEqualTo("PROCESSING");
            switch (calls.getAndIncrement()) {
                case 0 -> throw new AiClientException("ASR_BUSY");
                case 1 -> throw new AiClientException("VOICE_UNAVAILABLE");
                case 2 -> throw new AiClientException("VOICE_RESPONSE_INVALID");
            }
            return voice();
        };
        run(provider, now);
        var retry = queue.latest(tenant, profile);
        assertThat(retry.status()).isEqualTo("RETRYING");
        assertThat(retry.nextAttemptAt()).isAfter(now);
        run(provider, now);
        assertThat(calls.get()).isOne();
        run(provider, retry.nextAttemptAt());
        var recovery = queue.latest(tenant, profile);
        assertThat(recovery.status()).isEqualTo("RETRYING");
        assertThat(recovery.nextAttemptAt()).isAfter(retry.nextAttemptAt());
        run(provider, recovery.nextAttemptAt());
        var ambiguous = queue.latest(tenant,profile);
        assertThat(ambiguous.status()).isEqualTo("RETRYING");
        assertThat(count("SELECT COUNT(*) FROM sales_voice_enrollment_job WHERE tenant_id=UUID_TO_BIN(?) AND audio IS NOT NULL")).isOne();
        run(provider,ambiguous.nextAttemptAt());
        assertThat(calls.get()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT consented_at FROM sales_voice_profile WHERE tenant_id=UUID_TO_BIN(?)",
                java.sql.Timestamp.class, tenant.toString()).toInstant()).isEqualTo(now);
        assertThat(submit("same").status()).isEqualTo("SUCCEEDED");
        assertThat(profiles.read(tenant, profile, "测试").revision()).isOne();
        assertThat(count("SELECT COUNT(*) FROM sales_voice_enrollment_job WHERE tenant_id=UUID_TO_BIN(?) AND audio IS NOT NULL")).isZero();
        assertThat(count("SELECT COUNT(*) FROM sales_audit_log WHERE tenant_id=UUID_TO_BIN(?) AND action_code='SALES_VOICE_REGISTERED'")).isOne();
    }

    @Test void ambiguousDecoderResponseThroughHttpPreservesTheExactQueuedSampleForAutomaticRecovery() throws Exception {
        var endpoint=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var requests=new ArrayList<byte[]>();
        var json=new tools.jackson.databind.ObjectMapper();
        endpoint.createContext("/v1/voice-profile",exchange->{
            requests.add(exchange.getRequestBody().readAllBytes());
            boolean first=requests.size()==1;
            byte[] body=first?json.writeValueAsBytes(java.util.Map.of("detail","AUDIO_DECODE_FAILED")):json.writeValueAsBytes(voice());
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(first?422:200,body.length);
            try(var stream=exchange.getResponseBody()){stream.write(body);}
        });
        endpoint.start();
        try {
            String base="http://127.0.0.1:"+endpoint.getAddress().getPort();
            var client=new com.rigour.sales.infrastructure.integration.HttpFunasrSpeechTranscriber(null,
                    org.springframework.web.client.RestClient.builder(),base,base,"test".repeat(8));
            submit("decoder-recovery");
            run(client,now);
            var retry=queue.latest(tenant,profile);
            assertThat(retry.status()).isEqualTo("RETRYING");
            assertThat(jdbc.queryForObject("SELECT audio FROM sales_voice_enrollment_job WHERE tenant_id=UUID_TO_BIN(?)",byte[].class,tenant.toString()))
                    .containsExactly(audio);
            run(client,retry.nextAttemptAt());
            assertThat(queue.latest(tenant,profile).status()).isEqualTo("SUCCEEDED");
            assertThat(profiles.read(tenant,profile,"测试").revision()).isOne();
            assertThat(requests).hasSize(2).allSatisfy(body->assertThat(body).containsSubsequence(audio));
        } finally { endpoint.stop(0); }
    }

    @Test void expiredLeaseAndDeletionFenceOutLateProviderResults() {
        submit("pending");
        var first = queue.claim(now).orElseThrow();
        assertThat(queue.claim(now)).isEmpty();
        var recovered = queue.claim(now.plusSeconds(600)).orElseThrow();
        queue.complete(first, voice(), now.plusSeconds(601));
        assertThat(profiles.read(tenant, profile, "测试").registered()).isFalse();
        profiles.delete(tenant, profile, "测试", 0, now.plusSeconds(602));
        queue.complete(recovered, voice(), now.plusSeconds(603));
        assertThat(queue.latest(tenant, profile).status()).isEqualTo("CANCELLED");
        assertThat(profiles.read(tenant, profile, "测试").registered()).isFalse();
        assertThat(count("SELECT COUNT(*) FROM sales_voice_enrollment_job WHERE tenant_id=UUID_TO_BIN(?) AND audio IS NOT NULL")).isZero();
    }

    @Test void badAudioStopsRetryingAndAnOldClientUpdateSupersedesPendingRequests() {
        submit("no-speech");
        run(bytes -> {throw new AiClientException("VOICE_TOO_LITTLE_SPEECH");}, now);
        var rejected = queue.latest(tenant, profile);
        assertThat(rejected.status()).isEqualTo("REJECTED");
        assertThat(rejected.message()).contains("人声");
        assertThat(count("SELECT COUNT(*) FROM sales_voice_enrollment_job WHERE tenant_id=UUID_TO_BIN(?) AND audio IS NOT NULL")).isZero();
        assertThat(submit("new-sample").status()).isEqualTo("QUEUED");
        var work = queue.claim(now).orElseThrow();
        profiles.save(tenant, profile, "旧客户端", 0, voice(), now.plusSeconds(1));
        queue.complete(work, voice(), now.plusSeconds(2));
        assertThat(queue.latest(tenant, profile).status()).isEqualTo("CANCELLED");
        assertThat(profiles.read(tenant, profile, "测试").revision()).isOne();
    }

    @Test void multipartSubmissionIsVisibleByGetAndFinishesThroughTheExistingProfileEndpoint() throws Exception {
        var caller = new CallerIdentity("TENANT", actor, tenant, actor, null, UUID.randomUUID(), 1, 1, 1,
                Set.of(), Set.of("sales:context:read", "sales:recording:own:write"));
        var set = AuthorizationContext.class.getDeclaredMethod("set", CallerIdentity.class);
        set.setAccessible(true);
        set.invoke(null, caller);
        try {
            when(identity.current(any())).thenReturn(new SalesEmployeeIdentitySource.Employee(123, "EMP-123", "录音测试", 1, 1, 1));
            employees.register();
            var mvc = MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(new com.rigour.shared.core.web.GlobalExceptionHandler()).build();
            String url = SalesVoiceProfileApi.PATH + "/enrollments";
            mvc.perform(get(url)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("NONE"));
            mvc.perform(multipart(url).file("file", audio).param("requestId", "from-phone")
                            .param("revision", "0").param("consent", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("QUEUED"));
            mvc.perform(multipart(url).file("file", new byte[]{3}).param("requestId", "another-phone")
                            .param("revision", "0").param("consent", "true"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"))
                    .andExpect(jsonPath("$.message").value("已有一份声音登记正在处理，请刷新登记状态"));
            mvc.perform(get(url)).andExpect(jsonPath("$.data.requestId").value("from-phone"));
            run(bytes -> voice(), Instant.now().plusSeconds(2));
            mvc.perform(get(url)).andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.data.revision").value(0));
            mvc.perform(get(SalesVoiceProfileApi.PATH)).andExpect(jsonPath("$.data.registered").value(true))
                    .andExpect(jsonPath("$.data.revision").value(1));
            when(inference.enroll(any())).thenReturn(voice());
            mvc.perform(multipart(SalesVoiceProfileApi.PATH).file("file",audio).param("revision","1").param("consent","true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.registered").value(true))
                    .andExpect(jsonPath("$.data.revision").value(2));
            mvc.perform(get(url)).andExpect(jsonPath("$.data.status").value("CANCELLED"));

        } finally {
            var clear = AuthorizationContext.class.getDeclaredMethod("clear");
            clear.setAccessible(true);
            clear.invoke(null);
        }
    }

    private com.rigour.sales.api.v1.SalesVoiceProfileApi.EnrollmentStatus submit(String key) {
        return queue.submit(tenant, profile, actor, "测试", 0, key, audio, now);
    }
    private void run(SalesVoiceEnrollmentClient provider, Instant at) {
        new SalesVoiceEnrollmentWorker(queue, provider, Clock.fixed(at, ZoneOffset.UTC)).process();
    }
    private int count(String sql) { return jdbc.queryForObject(sql, Integer.class, tenant.toString()); }
    private static SalesVoiceEnrollmentClient.Enrollment voice() {
        var vector = new ArrayList<>(Collections.nCopies(192, 0.0));
        vector.set(0, 1.0);
        return new SalesVoiceEnrollmentClient.Enrollment("test-model", vector, 12000);
    }
}
