-- Type 16 acknowledged queue insertion only. Keep playback and user actions.
DELETE FROM playback_events WHERE type = 16;

DROP INDEX ix_radio_exact_report;

-- Keep attempt attribution, listening outcomes and ranker inputs.
ALTER TABLE recommendation_impressions
    DROP COLUMN radio_client,
    DROP COLUMN policy_version,
    DROP COLUMN model_version,
    DROP COLUMN context,
    DROP COLUMN queued_at,
    DROP COLUMN position,
    DROP COLUMN source,
    DROP COLUMN score,
    DROP COLUMN resolved_at;
