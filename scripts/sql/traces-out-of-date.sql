-- The jobs whose row in trace may be out of date: they have reported since it was as CERN had it (trace_read_at); they
-- have been found DONE since; or, of the rows from before that column, they have reported long after the trace ended. Among
-- them are those CERN had nothing for any more, and those the fetcher has not asked about yet.
SELECT job_id FROM job_info JOIN trace USING (job_id)
WHERE trace_set IS TRUE AND (trace_read_at < last_update
    OR status = 'DONE' AND status_read_at > coalesce(trace_read_at, '-infinity')
    OR trace_read_at IS NULL AND finaltimestamp < 1000 * (extract(epoch FROM last_update::timestamptz) - 1800))
ORDER BY job_id;
