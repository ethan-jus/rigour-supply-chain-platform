package com.rigour.sales.infrastructure.integration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.rigour.sales.api.SalesVoiceProfileController;
import com.rigour.sales.application.port.out.*;
import com.rigour.sales.application.service.*;
import com.rigour.sales.infrastructure.config.SalesRecordingAnalysisConfiguration;
import com.rigour.shared.audit.AuditSink;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.web.GlobalExceptionHandler;
import com.rigour.shared.file.FileStorage;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SalesInferenceAvailabilityTest {
    private final ApplicationContextRunner runner=new ApplicationContextRunner()
            .withUserConfiguration(SalesRecordingAnalysisConfiguration.class,HttpFunasrSpeechTranscriber.class,
                    SalesVoiceEnrollmentWorker.class,SalesRecordingAnalysisWorker.class,SalesVoiceProfileService.class)
            .withBean(Clock.class,Clock::systemUTC).withBean(RestClient.Builder.class,RestClient::builder)
            .withBean(FileStorage.class,()->mock(FileStorage.class))
            .withBean(SalesRecordingAnalysisRepository.class,()->mock(SalesRecordingAnalysisRepository.class))
            .withBean(SalesVoiceEnrollmentQueue.class,()->mock(SalesVoiceEnrollmentQueue.class))
            .withBean(SalesVoiceProfileRepository.class,()->mock(SalesVoiceProfileRepository.class))
            .withBean(SalesWorkContextService.class,()->mock(SalesWorkContextService.class))
            .withBean(SalesEmployeeProfileService.class,()->mock(SalesEmployeeProfileService.class))
            .withBean(AuditSink.class,()->mock(AuditSink.class))
            .withPropertyValues("rigour.sales.fieldwork.asr-base-url=http://transcriber",
                    "rigour.sales.fieldwork.voice-enrollment-base-url=http://enrollment",
                    "rigour.sales.fieldwork.asr-token="+"test".repeat(8));

    @Test void enrollmentOnlyAndLegacyAsrConfigurationsStartMatchingWorkers(){
        workers(false,false);
        workers(true,false,"rigour.sales.fieldwork.voice-enrollment-enabled=true");
        workers(true,true,"rigour.sales.fieldwork.asr-enabled=true");
        workers(false,true,"rigour.sales.fieldwork.asr-enabled=true","rigour.sales.fieldwork.voice-enrollment-enabled=false");
    }
    private void workers(boolean enrollment,boolean asr,String... properties){
        runner.withPropertyValues(properties).run(ctx->{
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBeansOfType(SalesVoiceEnrollmentWorker.class)).hasSize(enrollment?1:0);
            assertThat(ctx.getBeansOfType(SalesRecordingAnalysisWorker.class)).hasSize(asr?1:0);
            assertThat(ctx.containsBean("taskScheduler")).isEqualTo(enrollment||asr);
            if(enrollment)assertThat(ctx.getBean("taskScheduler")).isNotSameAs(ctx.getBean("salesVoiceEnrollmentScheduler"));
            assertThat(ctx.containsBean("salesVoiceEnrollmentScheduler")).isEqualTo(enrollment);
            assertThat(ctx.containsBean("salesRecordingAnalysisScheduler")).isEqualTo(asr);
            assertThat(ctx.getBeansOfType(HttpFunasrSpeechTranscriber.class)).hasSize(enrollment||asr?1:0);
        });
    }

    @Test void disabledEnrollmentReturnsServiceUnavailableWithoutRecordingAReceipt() {
        assertUnavailable(runner);
        assertUnavailable(runner.withPropertyValues("rigour.sales.fieldwork.asr-enabled=true","rigour.sales.fieldwork.voice-enrollment-enabled=false"));
    }

    private void assertUnavailable(ApplicationContextRunner configuration) {
        configuration.run(ctx->{
            var actor=UUID.randomUUID();
            var caller=new CallerIdentity("TENANT",actor,UUID.randomUUID(),actor,null,UUID.randomUUID(),1,1,1,
                    Set.of(),Set.of("sales:context:read","sales:recording:own:write"));
            var set=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);
            var clear=AuthorizationContext.class.getDeclaredMethod("clear");
            set.setAccessible(true);clear.setAccessible(true);set.invoke(null,caller);
            try {
                var mvc=MockMvcBuilders.standaloneSetup(new SalesVoiceProfileController(ctx.getBean(SalesVoiceProfileService.class)))
                        .setControllerAdvice(new GlobalExceptionHandler()).build();
                mvc.perform(multipart("/api/v1/sales/me/voice-profile/enrollments").file("file",new byte[]{1})
                        .param("requestId","disabled").param("revision","0").param("consent","true"))
                        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("SALES_VOICE_ENROLLMENT_DISABLED"));
                verifyNoInteractions(ctx.getBean(SalesVoiceEnrollmentQueue.class));
            } finally { clear.invoke(null); }
        });
    }
}
