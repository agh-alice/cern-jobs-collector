-- Of the DONE jobs that reported in the last day and have a trace: how many, and in percent how many of those traces ended
-- more than an hour before the job's last report. Such a trace is of an earlier run, which the fetcher replaces; or the
-- job's last report came very late.
SELECT count(*), round(100.0 * avg((t.finaltimestamp < 1000 * (extract(epoch FROM j.last_update::timestamptz) - 3600))::int), 2)
FROM job_info j JOIN trace t USING (job_id)
WHERE j.status = 'DONE' AND j.last_update > now() - interval '1 day';
