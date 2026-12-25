-- How many jobs of the last hour have a submit time that cannot be: after their start, or months before it. Then CERN's
-- answers about the status (GetPS) give another unit than those that MLClient's own loops got (GetJob). Submit times are
-- in seconds, those of a trace in milliseconds.
SELECT count(*)
FROM job_info j JOIN trace t USING (job_id)
WHERE j.last_update > now() - interval '1 hour' AND t.startedtimestamp > 0 AND j.job_submit_timestamp > 0
  AND (j.job_submit_timestamp > t.startedtimestamp / 1000 + 60 OR j.job_submit_timestamp < t.startedtimestamp / 1000 - 90 * 86400);
