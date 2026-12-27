-- Of the traces read in the last day: how many, and in percent how many have the course of their job's CPU, memory and disk
-- in trace_usage. Not every one can: where the job's agent never watched it, the trace has no line of the course.
SELECT count(*), round(100.0 * count(u.job_id) / nullif(count(*), 0), 1)
FROM job_info j JOIN trace t USING (job_id) LEFT JOIN trace_usage u USING (job_id)
WHERE j.trace_read_at > now() - interval '1 day';
