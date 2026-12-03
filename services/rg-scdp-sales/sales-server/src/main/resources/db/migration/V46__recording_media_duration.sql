-- Media playback time is independent of the deduplicated interval used for visit validity.
ALTER TABLE sales_recording_clip
    ADD COLUMN media_duration_ms BIGINT NULL COMMENT '服务端解析的完整音频时长；未解析为NULL';
