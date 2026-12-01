-- Resolve retained impressions again using listening time and attempt boundaries.
UPDATE recommendation_impressions
SET outcome = NULL, resolved_at = NULL
WHERE outcome IS NOT NULL AND created_at >= now() - interval '180 days';
