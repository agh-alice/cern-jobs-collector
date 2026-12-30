-- Of the jobs that fell silent in the last hour, how many have what they should have, in percent. Silent is not ended: jobs
-- can go on running for more than an hour after their last report. They have no trace, and only the last number says
-- whether traces are late. A ZOMBIE is one that CERN has lost touch with: it comes back or becomes EXPIRED, and has not ended
-- yet. In this order: jobs, description, status, submit time, still running, trace of those that ended.
SELECT count(*),
       round(100.0 * avg(jdl_set::int), 1),
       round(100.0 * avg((status IS NOT NULL)::int), 1),
       round(100.0 * avg((coalesce(job_submit_timestamp, 0) > 0)::int), 1),
       round(100.0 * avg((NOT trace_set AND coalesce(status, '') IN ('WAITING', 'ASSIGNED', 'STARTED', 'RUNNING', 'SAVING', 'ZOMBIE'))::int), 1),
       round(100.0 * avg(trace_set::int) FILTER (WHERE trace_set OR status NOT IN ('WAITING', 'ASSIGNED', 'STARTED', 'RUNNING', 'SAVING', 'ZOMBIE')), 1)
FROM job_info
WHERE last_update BETWEEN now() - interval '60 minutes' AND now() - interval '7 minutes';
