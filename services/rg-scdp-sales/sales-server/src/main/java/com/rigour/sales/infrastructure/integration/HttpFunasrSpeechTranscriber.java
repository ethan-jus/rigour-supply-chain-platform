package com.rigour.sales.infrastructure.integration;

import com.rigour.sales.application.port.out.SalesSpeechTranscriber;
import com.rigour.sales.domain.VoiceIdentity;
import com.rigour.sales.application.service.SalesRecordingActivityWorker;
import com.rigour.sales.application.port.out.SalesAudioAiClient.AiClientException;
import com.rigour.sales.application.port.out.SalesAudioAiClient.TranscriptSegment;
import com.rigour.shared.file.FileStorage;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

@Component
@ConditionalOnExpression("${rigour.sales.fieldwork.asr-enabled:false} or ${rigour.sales.fieldwork.voice-enrollment-enabled:false} or " + SalesRecordingActivityWorker.ENABLED)
public class HttpFunasrSpeechTranscriber implements SalesSpeechTranscriber, com.rigour.sales.application.port.out.SalesVoiceEnrollmentClient {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(HttpFunasrSpeechTranscriber.class);
    private final FileStorage files;
    private final RestClient client;
    private final String transcriptionEndpoint;
    private final String enrollmentEndpoint;
    private final String token;
    private final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();

    public HttpFunasrSpeechTranscriber(FileStorage files, RestClient.Builder builder,
            @Value("${rigour.sales.fieldwork.asr-base-url}") String base,
            @Value("${rigour.sales.fieldwork.voice-enrollment-base-url}") String enrollmentBase,
            @Value("${rigour.sales.fieldwork.asr-token}") String token) {
        if(token==null || token.length()<32) throw new IllegalStateException("ASR access token is missing");
        this.files=files;this.token=token;
        this.transcriptionEndpoint=base.replaceAll("/+$","")+"/v1/transcriptions";
        this.enrollmentEndpoint=enrollmentBase.replaceAll("/+$","")+"/v1/voice-profile";
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));factory.setReadTimeout(Duration.ofSeconds(420));
        this.client=builder.requestFactory(factory).requestInterceptor((request,body,execution)->{
            request.getHeaders().setContentLength(body.length);return execution.execute(request,body);
        }).build();
    }

    @Override public Enrollment enroll(byte[] audio) {
        var parts=new LinkedMultiValueMap<String,Object>();
        parts.add("file",new ByteArrayResource(audio){@Override public String getFilename(){return "voice.audio";}});
        try {
            var voice=client.post().uri(enrollmentEndpoint).headers(h->h.setBearerAuth(token))
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().body(Enrollment.class);
            if(voice==null||!com.rigour.sales.domain.VoiceIdentity.valid(voice.embedding())||voice.model()==null||voice.model().length()>128)
                throw new AiClientException("VOICE_RESPONSE_INVALID");
            return voice;
        } catch(org.springframework.web.client.RestClientResponseException e) {
            int status=e.getStatusCode().value();
            if (status != 422) {
                LOG.warn("Voice enrollment provider returned HTTP {}",status);
                throw new AiClientException(status == 429 ? "ASR_BUSY" : "VOICE_UNAVAILABLE");
            }
            String reason = "VOICE_RESPONSE_INVALID";
            try {
                String detail = json.readTree(e.getResponseBodyAsByteArray()).path("detail").asString("");
                reason = switch (detail) {
                    case "VOICE_DURATION", "VOICE_MULTIPLE", "VOICE_TOO_LITTLE_SPEECH", "VOICE_INCONSISTENT", "VOICE_QUALITY" -> detail;
                    case "AUDIO_DURATION_LIMIT" -> "VOICE_DURATION";
                    case "AUDIO_INVALID_MEDIA" -> "VOICE_AUDIO_INVALID";
                    default -> "VOICE_RESPONSE_INVALID";
                };
            } catch (RuntimeException ignored) { /* An ambiguous provider error must retain the sample for retry. */ }
            throw new AiClientException(reason);
        } catch(AiClientException e){throw e;} catch(RuntimeException e){throw new AiClientException("VOICE_UNAVAILABLE");}
    }

    private LinkedMultiValueMap<String,Object> audioParts(UUID tenant, String key) {
        byte[] bytes;
        try(var input=files.open(tenant.toString(),key)) {
            bytes=input.readNBytes(26_214_401);
        } catch(Exception error) { throw new AiClientException("ASR_AUDIO_READ_FAILED"); }
        if(bytes.length==0 || bytes.length>26_214_400) throw new AiClientException("ASR_AUDIO_SIZE_LIMIT");
        var parts=new LinkedMultiValueMap<String,Object>();
        parts.add("file",new ByteArrayResource(bytes){@Override public String getFilename(){return "clip.audio";}});
        return parts;
    }

    @Override public Activity measureActivity(UUID tenant, String key) {
        var parts = audioParts(tenant, key);
        parts.add("speaker_context", "[]");
        parts.add("activity_only", "true");
        var result = client.post().uri(transcriptionEndpoint).headers(h -> h.setBearerAuth(token))
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().body(Activity.class);
        if (result == null || result.noSpeechRanges() == null) throw new AiClientException("ASR_RESPONSE_INVALID");
        validateActivity(result);
        return result;
    }

    private static void validateActivity(Activity activity) {
        if (activity.durationMs() <= 0 || activity.durationMs() > 600_999) throw new AiClientException("ASR_RESPONSE_INVALID");
        long end = 0;
        for (var range : activity.noSpeechRanges()) {
            if (range == null || range.startMs() < end || range.endMs() <= range.startMs()
                    || range.endMs() > activity.durationMs()) throw new AiClientException("ASR_RESPONSE_INVALID");
            end = range.endMs();
        }
    }

    @Override public Result transcribe(UUID tenant, String key, List<SpeakerProfile> speakers, boolean measureVoiceActivity) {
        var parts = audioParts(tenant, key);
        parts.add("speaker_context",json.writeValueAsString(speakers));
        parts.add("include_voice_activity",Boolean.toString(measureVoiceActivity));
        try {
            var result=client.post().uri(transcriptionEndpoint).headers(h->h.setBearerAuth(token))
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().body(Response.class);
            if(result==null || result.transcript()==null || result.transcript().length()>100_000
                    || result.segments()==null || result.durationMs()<=0 || result.durationMs()>600_999
                    || result.model()==null || result.model().length()>128 || result.requestId()==null
                    || result.requestId().length()>128 || result.speakerModel()==null || result.speakerModel().length()>128
                    || result.speakerProfiles()==null || result.speakerProfiles().size()>64
                    || result.speakerProfiles().size()<speakers.size()) throw new AiClientException("ASR_RESPONSE_INVALID");
            for(int i=0;i<result.speakerProfiles().size();i++) {
                var profile=result.speakerProfiles().get(i);
                if(profile==null || profile.id()!=i || !VoiceIdentity.valid(profile.embedding())
                        || profile.samples().size()>2 || !profile.samples().stream().allMatch(VoiceIdentity::valid))
                    throw new AiClientException("ASR_RESPONSE_INVALID");
            }
            long previous=0;
            for(var segment:result.segments()) {
                if((segment.localSpeakerId()!=null && (segment.localSpeakerId()<0 || segment.localSpeakerId()>10000)) || segment.startMs()<previous || segment.endMs()<=segment.startMs()
                        || segment.endMs()>result.durationMs() || (segment.speakerId()!=null && (segment.speakerId()<0 || segment.speakerId()>=result.speakerProfiles().size())) || segment.text()==null || segment.text().length()>20_000)
                    throw new AiClientException("ASR_RESPONSE_INVALID");
                previous=segment.endMs();
            }
            var ranges = measureVoiceActivity ? result.noSpeechRanges() : null;
            if (ranges != null) {
                validateActivity(new Activity(result.durationMs(), ranges));
            }
            return new Result(result.transcript(),List.copyOf(result.segments()),result.model(),result.requestId(),result.speakerModel(),List.copyOf(result.speakerProfiles()), result.durationMs(), ranges);
        } catch(AiClientException error) { throw error; }
        catch(org.springframework.web.client.RestClientResponseException error) {
            throw new AiClientException(error.getStatusCode().value()==429?"ASR_BUSY":"ASR_HTTP_"+error.getStatusCode().value());
        } catch(RuntimeException error) { throw new AiClientException("ASR_UNAVAILABLE"); }
    }
    public record Response(String transcript,List<TranscriptSegment> segments,String model,String requestId,long durationMs,String speakerModel,List<SpeakerProfile> speakerProfiles, List<com.rigour.sales.application.port.out.RecordingMediaVerifier.SilentRange> noSpeechRanges) {}
}
