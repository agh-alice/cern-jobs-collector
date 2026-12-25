-- For the job details fetcher (docs/operations/job-details-fetcher.md), run by psql before it starts.
-- First the indexes, then two columns of its own (the end of this file).
--
-- Which jobs have no JDL, which no trace, and which have one but may be started again: without these
-- every look reads the whole table. CONCURRENTLY: the collector goes on writing.
--
-- None of them mentions last_update, on purpose: the collector changes it ~530 times a second, and an
-- index on it would make each change several times as expensive (no HOT updates). tests/test_landing.py checks it.

-- CloudNativePG reads its metrics as a member of pg_monitor, which may not read tables. This lets a metric count
-- the jobs the collector has heard of (tests/jobs_heard_of.sql).
GRANT SELECT ON job_info TO pg_monitor;

-- An index whose creation was interrupted stays behind, broken.
SELECT format('DROP INDEX CONCURRENTLY %I', c.relname)
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('job_info_no_jdl_idx', 'job_info_no_trace_idx', 'job_info_not_done_idx') AND NOT i.indisvalid
\gexec
CREATE INDEX CONCURRENTLY IF NOT EXISTS job_info_no_jdl_idx ON job_info (job_id) WHERE jdl_set IS FALSE;
CREATE INDEX CONCURRENTLY IF NOT EXISTS job_info_no_trace_idx ON job_info (job_id) WHERE trace_set IS FALSE;
CREATE INDEX CONCURRENTLY IF NOT EXISTS job_info_not_done_idx ON job_info (job_id) WHERE trace_set IS TRUE AND status IS DISTINCT FROM 'DONE';

-- When the fetcher sent the question whose answer is in the row, by its own clock; NULL for rows from before. Looked up
-- first: ADD COLUMN IF NOT EXISTS locks the table before it looks. MLClient writes this table 700 times a second, so this
-- waits 2 s for its lock and no longer; then psql fails, and the pod starts it again: the nightly, too, holds the table for
-- a while. (More than deadlock_timeout, 1 s, or an autovacuum at work on the table would not be made to give way.)
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND attname = 'trace_read_at' AND NOT attisdropped) THEN
    SET LOCAL lock_timeout = '2s';
    -- first those of trace, so that nothing waits for them while job_info is locked
    COMMENT ON COLUMN trace.requestedTTL IS
      'The time to live, in seconds, that the job asked for, in its last run. -1: not known here; the job''s description has it';
    COMMENT ON COLUMN trace.masterJobID IS 'The job that this one is a part of. -1: not known here; the job''s description has it';
    COMMENT ON COLUMN trace.wallTime IS 'Core-seconds, not elapsed time';
    ALTER TABLE job_info ADD COLUMN status_read_at timestamptz, ADD COLUMN trace_read_at timestamptz;
    COMMENT ON COLUMN job_info.status_read_at IS
      'When the job details fetcher sent the question whose answer gave status and job_submit_timestamp. A status that is confirmed is not written again. NULL: from before';
    COMMENT ON COLUMN job_info.trace_read_at IS
      'The row in trace is as of this moment: when the job details fetcher sent the last question that CERN answered with a trace. Earlier than last_update: the row may be out of date (the job may have run again). NULL: no answer since this column is there';
  END IF;
END
$$;
