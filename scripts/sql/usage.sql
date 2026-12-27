-- Of the traces read in the last day: how many, in percent how many have their row in trace_usage, and in percent how many
-- of those rows hold no line. Every row of trace that is written gets one; a trace that was only confirmed, and is from before
-- the table, has none. A row holds no line where the job's agent never watched it.
SELECT count(*), round(100.0 * count(u.job_id) / nullif(count(*), 0), 1),
       round(100.0 * count(*) FILTER (WHERE cardinality(u.run_seconds) = 0) / nullif(count(u.job_id), 0), 1)
FROM job_info j JOIN trace t USING (job_id) LEFT JOIN trace_usage u USING (job_id)
WHERE j.trace_read_at > now() - interval '1 day';
