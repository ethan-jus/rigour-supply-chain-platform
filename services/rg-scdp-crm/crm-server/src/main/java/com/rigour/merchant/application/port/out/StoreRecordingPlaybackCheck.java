package com.rigour.merchant.application.port.out;

import java.time.Instant;
import java.util.UUID;

public interface StoreRecordingPlaybackCheck {
    boolean playedForReview(UUID capture, String version, Instant since);
}
