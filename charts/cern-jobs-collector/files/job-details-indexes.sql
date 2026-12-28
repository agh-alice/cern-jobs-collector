-- For the job details fetcher (docs/operations/job-details-fetcher.md), run by psql before it starts, after job-tables.sql.
-- First the indexes, then columns of its own, and site may be NULL (the end of this file).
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

-- When the fetcher sent the question whose answer is in the row, by its own clock; and what CERN's queue says of a job with
-- its status (docs/decisions/0012). NULL for rows from before. Looked up first: ADD COLUMN IF NOT EXISTS locks the table
-- before it looks, and a column that is there takes no lock here at all.
--
-- And site, which MLClient made NOT NULL, may be NULL: the new collector gives a job its row without one, and the fetcher
-- fills it in from the trace (docs/decisions/0010). Until this is done that collector cannot write job_info, and tries again.
--
-- ALTER TABLE takes the whole table, and while it waits for that, everybody else waits behind it, MLClient's writes, 700 a
-- second, too. So it waits 2 s and no longer, five times at most, 10 s apart, and then fails and says who holds the table:
-- Kubernetes starts it again, after a growing pause. (More than deadlock_timeout, 1 s, or an autovacuum at work on the
-- table would not be made to give way.)
DO $$
DECLARE
  held text[];
  holders text;
BEGIN
  IF (SELECT count(*) FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND NOT attisdropped
        AND attname IN ('status_read_at', 'trace_read_at', 'resubmissions', 'error_code', 'priority', 'price')) = 6
     AND NOT (SELECT attnotnull FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND attname = 'site') THEN
    RETURN;
  END IF;
  SET LOCAL lock_timeout = '2s';
  FOR try IN 1..5 LOOP
    BEGIN
      ALTER TABLE job_info ADD COLUMN IF NOT EXISTS status_read_at timestamptz, ADD COLUMN IF NOT EXISTS trace_read_at timestamptz,
        ADD COLUMN IF NOT EXISTS resubmissions integer, ADD COLUMN IF NOT EXISTS error_code integer, ADD COLUMN IF NOT EXISTS priority integer,
        ADD COLUMN IF NOT EXISTS price real, ALTER COLUMN site DROP NOT NULL;
      COMMENT ON COLUMN job_info.site IS
        'Where the job ran: from the new collector''s rows, the site of its last run as its trace says it, NULL until that is read; from MLClient, the site of its first report';
      COMMENT ON COLUMN job_info.status_read_at IS
        'When the job details fetcher sent the question whose answer gave status, job_submit_timestamp, resubmissions, error_code, priority and price. A status that is confirmed is not written again. NULL: from before';
      COMMENT ON COLUMN job_info.trace_read_at IS
        'The row in trace is as of this moment: when the job details fetcher sent the last question that CERN answered with a trace. Earlier than last_update: the row may be out of date (the job may have run again). NULL: no answer since this column is there';
      COMMENT ON COLUMN job_info.resubmissions IS
        'How often CERN has taken the job anew (resubmission in its queue), as of status_read_at: 0 in its first run. CERN counts at a resubmission, and when a job goes to WAITING, ERROR_EW or EXPIRED. 0 also where CERN gives none. NULL: no status written since this column is there';
      COMMENT ON COLUMN job_info.error_code IS
        'The error that CERN''s queue has for the job (error), as of status_read_at: mostly the exit code that its agent sent, negative where that is the agent''s own; emptied at a resubmission. NULL: CERN has none (-1), or no status written since this column is there';
      COMMENT ON COLUMN job_info.priority IS
        'The job''s priority in CERN''s queue (priority), as of status_read_at. 0 also where CERN gives none. NULL: no status written since this column is there';
      COMMENT ON COLUMN job_info.price IS
        'The job''s price in CERN''s queue (price), from its description, as of status_read_at. 0 where CERN gives none. NULL: no status written since this column is there';
      RETURN;
    EXCEPTION WHEN lock_not_available THEN
      RAISE NOTICE 'job_info is held: try % of 5 to add the columns and to let site be NULL', try;
    END;
    IF try < 5 THEN
      PERFORM pg_sleep(10);
    END IF;
  END LOOP;
  -- Who holds it: what is still there a second later, so not one of the collector's short writes. No query texts.
  SELECT array_agg(virtualtransaction) INTO held FROM pg_locks WHERE relation = 'job_info'::regclass AND granted AND pid <> pg_backend_pid();
  PERFORM pg_sleep(1);
  SELECT string_agg(DISTINCT format('%s (%s, %s on %s)', coalesce(nullif(application_name, ''), 'a program without a name'),
      coalesce(state, 'state not shown to this user'), mode, relation::regclass), ', ') INTO holders
    FROM pg_locks LEFT JOIN pg_stat_activity USING (pid)
    WHERE relation = 'job_info'::regclass AND granted AND virtualtransaction = ANY(held) AND pid <> pg_backend_pid();
  RAISE EXCEPTION 'could not add the job details fetcher''s columns to job_info, or let site be NULL: five tries, each waited 2 s for the lock. Held by: %',
      coalesce(holders, 'nobody any more')
    USING HINT = 'Kubernetes starts this step again, after a growing pause, and the job details fetcher starts when it has worked. If it goes on like this, see why that program holds the table so long, and end its session if it should not.';
END
$$;

-- The comments on trace, after the columns and by themselves: they are not worth waiting for, and whoever holds trace must
-- keep neither the columns nor the fetcher away. Written where they are missing or say something else, so that a new text
-- reaches a table that is there; what is not written now, the next start writes.
DO $$
DECLARE
  one record;
BEGIN
  SET LOCAL lock_timeout = '2s';
  FOR one IN SELECT known.name, known.says FROM (VALUES
    ('requestedttl', 'The time to live, in seconds, that the job asked for, in its last run. -1: not known here; the job''s description has it'),
    ('masterjobid', 'The job that this one is a part of. -1: not known here; the job''s description has it'),
    ('finaltimestamp', 'When the job reached a final state, in milliseconds since 1970. Where its status says that it has ended and its trace says no end, as of a killed job: the time of the trace''s last line. Such a row, and no other, has savingTimestamp <= 0 OR lastStatusChangeTimestamp < finalTimestamp'),
    ('walltime', 'Core-seconds, not elapsed time'),
    ('maxrss', 'Bytes: the greatest memory (PSS) in the lines of the course in the trace. A line comes every 10 minutes, and the peak between two lines can be higher: trace_usage.rss_max_mb'),
    ('maxvirt', 'Bytes: the greatest memory with what is swapped out (PSS and swap PSS) in the lines of the course in the trace. A line comes every 10 minutes, and the peak between two lines can be higher: trace_usage.virtual_max_mb')
  ) AS known (name, says) JOIN pg_attribute a ON a.attrelid = 'trace'::regclass AND a.attname = known.name
  WHERE col_description(a.attrelid, a.attnum) IS DISTINCT FROM known.says LOOP
    EXECUTE format('COMMENT ON COLUMN trace.%I IS %L', one.name, one.says);
  END LOOP;
EXCEPTION WHEN lock_not_available THEN
  RAISE NOTICE 'trace is held: its comments are not written now';
END
$$;
