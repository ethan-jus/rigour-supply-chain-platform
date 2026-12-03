package com.rigour.sales.application.port.out;

import com.rigour.sales.api.v1.model.VisitRecordingPlayback.Part;
import java.util.List;
import java.util.UUID;

public interface RecordingAssembler {
    record Source(UUID clipId, byte[] bytes) {}
    record Result(byte[] bytes, long durationMs, List<Part> parts) {}
    Result assemble(List<Source> sources);
}
