-- How long ago the newest change that the new collector has written happened, in seconds. By seq, which has an index.
SELECT round(extract(epoch FROM now() - max(status_time)))
FROM (SELECT status_time FROM job_status_changes ORDER BY seq DESC LIMIT 1000) newest;
