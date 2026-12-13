ALTER TABLE playback_events
    ADD COLUMN segment_id uuid,
    ADD COLUMN segment_listened_ms integer;
