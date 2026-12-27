-- The computing elements that the traces of the jobs of the last day name and site_names does not have, each with how many
-- of those jobs. Their job_info.site is NULL. docs/operations/job-details-fetcher.md says how to add one.
SELECT t.site, count(*)
FROM job_info j JOIN trace t USING (job_id)
WHERE j.last_update > now() - interval '1 day' AND t.site <> '' AND NOT EXISTS (SELECT FROM site_names n WHERE n.trace_site = t.site)
GROUP BY t.site
ORDER BY count(*) DESC, t.site;
