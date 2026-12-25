-- How long ago the last report of a job was written, in seconds, and how many jobs had one in the last minute. Of the newest
-- 100,000 jobs, through the primary key: last_update has no index, on purpose, and the table is large.
SELECT round(extract(epoch FROM now() - max(last_update))), count(*) FILTER (WHERE last_update > now() - interval '1 minute')
FROM (SELECT last_update FROM job_info ORDER BY job_id DESC LIMIT 100000) newest;
