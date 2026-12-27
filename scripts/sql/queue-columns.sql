-- Whether job_info has the columns of what CERN's queue says of a job. A fetcher that is older has not added them, and a
-- question that names them would fail whole.
SELECT count(*) = 4 FROM pg_attribute
WHERE attrelid = to_regclass('job_info') AND attname IN ('resubmissions', 'error_code', 'priority', 'price') AND NOT attisdropped;
