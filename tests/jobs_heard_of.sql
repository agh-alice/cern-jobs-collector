-- How many jobs the collector has had a report of in the last minute, of the newest 100,000.
-- A copy: datalake-v2 owns it (envs/prod/storage/templates/landing-metrics.yaml) and lets CloudNativePG export it as
-- cnpg_landing_collector_jobs_heard_of, for its alert LandingWritesStalled. test_landing.py holds the chart's probe
-- against it.
SELECT count(*) AS jobs_heard_of FROM (SELECT last_update FROM job_info ORDER BY job_id DESC LIMIT 100000) newest WHERE last_update > now() - interval '1 minute'
