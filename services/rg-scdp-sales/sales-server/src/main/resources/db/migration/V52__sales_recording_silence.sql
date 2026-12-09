ALTER TABLE sales_recording_clip
    ADD COLUMN recording_signal JSON NULL COMMENT '解码时长和全零音频的起止毫秒，NULL为未检测';

ALTER TABLE sales_recording_session
    ADD COLUMN silent_duration_ms BIGINT NULL COMMENT '已检出的实录静音区间并集，NULL为未检测';
