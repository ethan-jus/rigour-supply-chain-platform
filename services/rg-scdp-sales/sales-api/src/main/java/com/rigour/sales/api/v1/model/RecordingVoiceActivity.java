package com.rigour.sales.api.v1.model;

import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 仅汇总全部已完成声学分析的录音，播放时间轴按片段时长拼接。 */
public record RecordingVoiceActivity(long measuredMs, long noSpeechMs, Integer maximumNoSpeechPercent, List<Window> windows) {
    public record Window(UUID clipId, long startMs, long endMs) {}

    public static RecordingVoiceActivity summary(Long measuredMs, Long noSpeechMs, Integer limit) {
        if (measuredMs == null || noSpeechMs == null || measuredMs <= 0) return null;
        return new RecordingVoiceActivity(measuredMs, noSpeechMs, limit, List.of());
    }

    @JsonProperty("reviewReason")
    public String reviewReason() {
        if (maximumNoSpeechPercent == null || noSpeechMs * 100 <= measuredMs * maximumNoSpeechPercent) return null;
        return noSpeechMs == measuredMs ? "NO_SPEECH" : "HIGH_NO_SPEECH";
    }

    @JsonProperty("noSpeechPercent")
    public double noSpeechPercent() {
        if (measuredMs == noSpeechMs) return 100;
        return Math.min(99.9, Math.round(1000.0 * noSpeechMs / measuredMs) / 10.0);
    }
}
