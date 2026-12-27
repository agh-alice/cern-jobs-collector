-- How many jobs have dropped out of the fetcher's look without an end: their last report is 1 to 2 days old, they have no
-- trace, and no final status. The fetcher asks about a job for a day after its last report. So an end that was never told, of
-- a job that had run for longer, is not found, nor is one that came while nothing asked (docs/decisions/0010).
SELECT count(*)
FROM job_info
WHERE trace_set IS FALSE AND last_update BETWEEN now() - interval '2 days' AND now() - interval '1 day'
  AND coalesce(status, '') NOT IN ('DONE', 'DONE_WARN', 'EXPIRED', 'KILLED', 'FAILED', 'FAULTY', 'INCORRECT')
  AND coalesce(status, '') NOT LIKE 'ERROR\_%';
