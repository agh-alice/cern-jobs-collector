-- CERN's counts of jobs by site as CSV with a header, for scripts/counts.sh, which sets the variables: counts, the table or
-- view; since and until, empty for none; back, how far back without since; site, '*' for all. The sets, hours or days that
-- begin at since or later and before until.
SET timezone = 'UTC';
COPY (
  SELECT * FROM :"counts"
  WHERE at >= coalesce(nullif(:'since', '')::timestamptz, now() - :'back'::interval)
    AND at < coalesce(nullif(:'until', '')::timestamptz, 'infinity')
    AND (:'site' = '*' OR site = :'site')
  ORDER BY at, site
) TO STDOUT WITH (FORMAT csv, HEADER);
