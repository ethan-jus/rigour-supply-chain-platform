package com.rigour.sales.api.v1.model;

import java.time.Instant;
import java.util.List;

/** 检出静音的实录时间窗。complete 表示已有录音均已完成静音测量。 */
public record RecordingSilence(long durationMs, boolean complete, List<Period> periods) {
    public record Period(Instant from, Instant to) {}
}
