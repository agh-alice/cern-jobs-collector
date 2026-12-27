-- Of the jobs that ended and whose last report is less than a day old: how many; in percent how many have had a status
-- written since job_info has what CERN's queue says along with it; and, of all of them, in percent how many have each of the
-- four set: resubmissions, an error code, a priority and a price. CERN's library gives 0 where CERN has none (an error code:
-- none, and NULL here), so a share of 0 says that CERN does not fill it, and resubmissions are 0 in most jobs anyway.
SELECT count(*),
       round(100.0 * count(resubmissions) / nullif(count(*), 0), 1),
       round(100.0 * count(*) FILTER (WHERE resubmissions <> 0) / nullif(count(*), 0), 1),
       round(100.0 * count(error_code) / nullif(count(*), 0), 1),
       round(100.0 * count(*) FILTER (WHERE priority <> 0) / nullif(count(*), 0), 1),
       round(100.0 * count(*) FILTER (WHERE price <> 0) / nullif(count(*), 0), 1)
FROM job_info
WHERE last_update > now() - interval '1 day'
  AND (status IN ('DONE', 'DONE_WARN', 'EXPIRED', 'KILLED', 'FAILED', 'FAULTY', 'INCORRECT') OR status LIKE 'ERROR\_%');
