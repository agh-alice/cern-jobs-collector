-- The three tables of the programs, for a database that MLClient has never been at: it makes them itself, when it first gets
-- there. Run by psql before job-details-indexes.sql, in the fetcher's pod. Where the tables are there, this does nothing and
-- takes no lock.
--
-- The columns are MLClient's (tests/collector_schema.sql, which tests/fast/test_agreement.py holds this to), but for one
-- thing: site may be NULL. A job gets its row before anything says where it runs (docs/decisions/0010).
CREATE TABLE IF NOT EXISTS mon_jdls (
  job_id bigint NOT NULL,
  LPMJobTypeID varchar(255),
  full_jdl text NOT NULL
);

CREATE TABLE IF NOT EXISTS job_info (
  job_id bigint PRIMARY KEY,
  jdl_set boolean DEFAULT false,
  trace_set boolean DEFAULT false,
  status text DEFAULT NULL,
  job_submit_timestamp bigint,
  last_update timestamp DEFAULT now(),
  site varchar(255)
);

CREATE TABLE IF NOT EXISTS trace (
  job_id bigint PRIMARY KEY,
  aliEnCpuEfficiency decimal,
  cpuTime decimal,
  host text,
  maxRSS bigint,
  cpuEfficiency text,
  finalTimestamp bigint,
  masterJobID bigint,
  pid bigint,
  requestedCPUs int,
  requestedTTL bigint,
  runningTimestamp bigint,
  savingTimestamp bigint,
  startedTimestamp bigint,
  wallTime int,
  maxVirt bigint,
  site text,
  lastStatusChangeTimestamp bigint
);

-- What MLClient's own step `schema` adds (templates/mlclient.yaml), and looked up first as there: the IF NOT EXISTS forms
-- lock the table before they look. seq says which of several JDLs of a job was written last; the index is for whoever
-- deletes old jobs.
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'mon_jdls'::regclass AND attname = 'seq' AND NOT attisdropped) THEN
    ALTER TABLE mon_jdls ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY;
  END IF;
  IF to_regclass('mon_jdls_job_id_idx') IS NULL THEN
    CREATE INDEX mon_jdls_job_id_idx ON mon_jdls (job_id);
  END IF;
END
$$;
