package com.rigour.sales.api.v1.model;

import java.util.List;
import java.util.UUID;

/** One playable recording. Parts are internal offsets for transcription alignment, not business files. */
public record VisitRecordingPlayback(String version, long durationMs, List<Part> parts) {
    public VisitRecordingPlayback { parts = List.copyOf(parts); }
    public record Part(UUID clipId, long offsetMs, long durationMs) {}
}
