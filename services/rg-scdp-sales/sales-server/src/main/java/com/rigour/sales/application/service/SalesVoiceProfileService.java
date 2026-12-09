package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.SalesVoiceProfileApi.Profile;
import com.rigour.sales.api.v1.SalesVoiceProfileApi.EnrollmentStatus;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentQueue;
import com.rigour.sales.application.port.out.SalesVoiceEnrollmentClient;
import com.rigour.sales.application.port.out.SalesVoiceProfileRepository;
import com.rigour.sales.domain.VoiceIdentity;
import com.rigour.shared.audit.*;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.core.api.ErrorCode;
import java.time.*;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class SalesVoiceProfileService {
    private final SalesWorkContextService context;
    private final SalesEmployeeProfileService employees;
    private final SalesVoiceProfileRepository profiles;
    private final ObjectProvider<SalesVoiceEnrollmentClient> speech;
    private final SalesVoiceEnrollmentQueue queue;
    private final boolean enrollmentEnabled;
    private final AuditSink audit;
    private final Clock clock;
    public SalesVoiceProfileService(SalesWorkContextService context,SalesEmployeeProfileService employees,
            SalesVoiceProfileRepository profiles,ObjectProvider<SalesVoiceEnrollmentClient> speech,AuditSink audit,Clock clock,
            SalesVoiceEnrollmentQueue queue, @Value(SalesVoiceEnrollmentWorker.ENABLED) boolean enrollmentEnabled) {
        this.enrollmentEnabled=enrollmentEnabled;
        this.context=context;this.employees=employees;this.profiles=profiles;this.speech=speech;this.audit=audit;this.clock=clock;this.queue=queue;
    }
    public Profile read() {return change(null,0,false,false);}
    public Profile register(byte[] audio,long revision,boolean consent) {
        validateSample(audio, consent);
        return change(audio,revision,true,false);
    }
    public EnrollmentStatus latestEnrollment() {
        var caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission("sales:context:read");
        var identity = context.resolveIdentity(caller,clock.instant());
        return queue.latest(caller.tenantId(), identity.profile().id());
    }
    public EnrollmentStatus submitEnrollment(byte[] audio, long revision, boolean consent, String requestId) {
        var caller = SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission("sales:recording:own:write");
        validateSample(audio, consent);
        if (revision < 0 || requestId == null || !requestId.matches("[a-zA-Z0-9_.:-]{1,96}"))
            throw new RequestValidationException("声音登记请求编号或版本无效");
        requireEnrollmentClient();
        Instant now = clock.instant();
        var identity = context.resolveIdentity(caller, now);
        return queue.submit(caller.tenantId(), identity.profile().id(), caller.userId(),
                employees.profile().employeeName(), revision, requestId, audio, now);
    }
    private SalesVoiceEnrollmentClient requireEnrollmentClient() {
        if(!enrollmentEnabled)throw new BusinessException(ErrorCode.SALES_VOICE_ENROLLMENT_DISABLED);
        var client = speech.getIfAvailable();
        if(client==null)throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        return client;
    }
    private static void validateSample(byte[] audio, boolean consent) {
        if(!consent)throw new RequestValidationException("请确认声音登记用途后继续");
        if(audio==null||audio.length==0||audio.length>2_097_152)throw sampleRejected("请重新录制约 18 秒本人说话的声音");
    }
    public Profile delete(long revision) {return change(null,revision,true,true);}
    private static BusinessException sampleRejected(String message) {
        return new BusinessException(ErrorCode.SALES_VOICE_SAMPLE_REJECTED, message, java.util.List.of());
    }
    static String sampleProblem(String code) {
        return switch (code) {
            case "VOICE_AUDIO_INVALID" -> "录音文件无法解码，请重新录制本人声音";
            case "VOICE_DURATION" -> "录音时长不足或过长，请跟随倒计时录完";
            case "VOICE_TOO_LITTLE_SPEECH" -> "清晰人声不足 8 秒，请靠近手机，连续读完提示的两句话";
            case "VOICE_MULTIPLE" -> "录到了其他声音，请关闭背景播放，在安静处独自重录";
            case "VOICE_INCONSISTENT", "VOICE_QUALITY" -> "声音特征不够稳定，请靠近麦克风，用平时说话的音量再读一次";
            default -> null;
        };
    }
    private Profile change(byte[] audio,long revision,boolean write,boolean delete) {
        var caller=SalesWorkContextService.requireTenantCaller();
        AuthorizationContext.requirePermission(write?"sales:recording:own:write":"sales:context:read");
        var identity=context.resolveIdentity(caller,clock.instant());
        String name=employees.profile().employeeName();
        var id=identity.profile().id();
        if(!write)return profiles.read(caller.tenantId(),id,name);
        Profile result;
        if(delete)result=profiles.delete(caller.tenantId(),id,name,revision,clock.instant());
        else {
            if(profiles.read(caller.tenantId(),id,name).revision()!=revision)throw new RequestValidationException("声音登记已变化，请刷新后重试");
            var client=requireEnrollmentClient();
            SalesVoiceEnrollmentClient.Enrollment voice;
            try{voice=client.enroll(audio);}catch(com.rigour.sales.application.port.out.SalesAudioAiClient.AiClientException e){
                String reason = sampleProblem(e.code());
                if (reason != null) throw sampleRejected(reason);
                throw switch (e.code()) {
                    case "ASR_BUSY" -> new BusinessException(ErrorCode.RATE_LIMITED, "识别服务正忙，请稍后用本次录音重试", java.util.List.of());
                    default -> new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "识别服务暂时不可用，稍后可用本次录音重试", java.util.List.of());
                };
            }
            if(!VoiceIdentity.valid(voice.embedding())||voice.speechMs()<8000)throw sampleRejected("有效人声不足，请靠近手机重新录制");
            result=profiles.save(caller.tenantId(),id,name,revision,voice,clock.instant());
        }
        audit.append(new AuditEvent(caller.tenantId().toString(),RequestContext.getRequestId(),caller.userId().toString(),
                delete?"SALES_VOICE_DELETED":"SALES_VOICE_REGISTERED","SALES_PROFILE",id.toString(),
                Map.of("revision",Long.toString(result.revision())),OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC)));
        return result;
    }
}
