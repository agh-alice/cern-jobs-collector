-- The tables of the programs, run by psql before job-details-indexes.sql, in the fetcher's pod. Where they are there, this
-- does nothing and keeps nobody waiting.
--
-- First the three of MLClient, for a database that it has never been at: it makes them itself, when it first gets there.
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

-- The lists of the greatest memory and disk so far came later than their table (docs/decisions/0011). NULL in the rows
-- written before, and without a default, which would make those rows look written with them. Without these columns the
-- fetcher's statement would be refused and no course written, so unlike a comment they are worth a wait, and this step fails
-- rather than go on without them. As for job_info (job-details-indexes.sql): ALTER TABLE takes the whole table, and while it
-- waits for that, everybody else waits behind it. So it waits 2 s and no longer, five times at most, 10 s apart, and then
-- fails and says who holds the table: Kubernetes starts it again, after a growing pause. Where they are there, or there is no
-- table yet, no lock is taken.
DO $$
DECLARE
  held text[];
  holders text;
BEGIN
  IF to_regclass('trace_usage') IS NULL THEN
    RETURN;
  END IF;
  IF (SELECT count(*) FROM pg_attribute WHERE attrelid = 'trace_usage'::regclass AND NOT attisdropped
        AND attname IN ('rss_max_mb', 'virtual_max_mb', 'disk_max_mb')) = 3 THEN
    RETURN;
  END IF;
  SET LOCAL lock_timeout = '2s';
  FOR try IN 1..5 LOOP
    BEGIN
      ALTER TABLE trace_usage ADD COLUMN IF NOT EXISTS rss_max_mb real[], ADD COLUMN IF NOT EXISTS virtual_max_mb real[],
        ADD COLUMN IF NOT EXISTS disk_max_mb integer[];
      RETURN;
    EXCEPTION WHEN lock_not_available THEN
      RAISE NOTICE 'trace_usage is held: try % of 5 to add its columns', try;
    END;
    IF try < 5 THEN
      PERFORM pg_sleep(10);
    END IF;
  END LOOP;
  -- Who holds it: what is still there a second later, so not one of the fetcher's writes. No query texts.
  SELECT array_agg(virtualtransaction) INTO held FROM pg_locks WHERE relation = 'trace_usage'::regclass AND granted AND pid <> pg_backend_pid();
  PERFORM pg_sleep(1);
  SELECT string_agg(DISTINCT format('%s (%s, %s on %s)', coalesce(nullif(application_name, ''), 'a program without a name'),
      coalesce(state, 'state not shown to this user'), mode, relation::regclass), ', ') INTO holders
    FROM pg_locks LEFT JOIN pg_stat_activity USING (pid)
    WHERE relation = 'trace_usage'::regclass AND granted AND virtualtransaction = ANY(held) AND pid <> pg_backend_pid();
  RAISE EXCEPTION 'could not add the columns rss_max_mb, virtual_max_mb and disk_max_mb to trace_usage: five tries, each waited 2 s for the lock. Held by: %',
      coalesce(holders, 'nobody any more')
    USING HINT = 'Kubernetes starts this step again, after a growing pause, and the job details fetcher starts when it has worked. If it goes on like this, see why that program holds the table so long, and end its session if it should not.';
END
$$;

-- Ours: how each job's use of CPU, memory and disk went, from the lines of its trace. The fetcher writes a row in every
-- statement that writes a row of trace, and deletes none (docs/decisions/0011). No foreign key: rows are deleted table by
-- table. The comments say what each number is, and are written where they are missing or say something else: so a new text
-- reaches a table that is there. Where nothing is to be written, nothing is locked; and none is worth a wait or a stop.
DO $$
DECLARE
  about text := 'How a job used CPU, memory and disk in its last run, from the lines its agent at CERN writes into the trace: at the start, every 10 minutes, at changes of state and at the end. One row a job, written with every write of its row of trace; with empty lists where the trace has no such line. All lists of a row have the same length and order, one value for each line, and no value is NULL. No list is NULL either, but rss_max_mb, virtual_max_mb and disk_max_mb in rows written before they were there';
  one record;
BEGIN
  IF to_regclass('trace_usage') IS NULL THEN
    CREATE TABLE trace_usage (
      job_id bigint PRIMARY KEY,
      run_seconds integer[] NOT NULL,
      core_seconds integer[] NOT NULL,
      cpu_percent real[] NOT NULL,
      cpu_seconds real[] NOT NULL,
      memory_percent real[] NOT NULL,
      rss_mb real[] NOT NULL,
      virtual_mb real[] NOT NULL,
      disk_mb integer[] NOT NULL,
      rss_max_mb real[],
      virtual_max_mb real[],
      disk_max_mb integer[]
    );
  END IF;
  SET LOCAL lock_timeout = '2s';
  IF obj_description('trace_usage'::regclass) IS DISTINCT FROM about THEN
    EXECUTE format('COMMENT ON TABLE trace_usage IS %L', about);
  END IF;
  FOR one IN SELECT known.name, known.says FROM (VALUES
    ('job_id', 'As in trace and job_info'),
    ('run_seconds', 'Seconds of the clock since the job''s last run started, at each line: when the central services got the line, less when they noted the change to STARTED (the first line kept where they noted none). Never negative, never falls'),
    ('core_seconds', 'CERN''s RUNTIME at each line: the time the job had run multiplied by the cores it was given, as trace.wallTime. trace.requestedCPUs is not always that number. The last lines can repeat the one before, as where a job failed: its agent had nothing newer then, and only run_seconds goes on'),
    ('cpu_percent', 'cpu_seconds in percent of core_seconds: of the job''s own cores, as a mean since the start; 100 when all were busy all the time, and can be above (CERN CPUUSAGE). Of no use where cpu_seconds does not begin near 0'),
    ('cpu_seconds', 'CPU time of all cores together, in seconds (CERN CPUTIME). It can begin far above 0, with the CPU time of an earlier job on the same machine, where the agent takes over a counter that goes on: 27 December 2026 at ORNL, UPB, UiB and GSI. The job''s own is the last value less the first; from line to line it is right'),
    ('memory_percent', 'Memory used, in percent of the machine''s (CERN MEMUSAGE)'),
    ('rss_mb', 'Resident memory in MiB, shared pages counted in proportion: the PSS (CERN RMEM)'),
    ('virtual_mb', 'rss_mb and what is swapped out, in MiB: PSS and swap PSS, not the size of the address space (CERN VMEM)'),
    ('disk_mb', 'Size of the job''s working directory in MB (CERN DISK)'),
    ('rss_max_mb', 'The greatest rss_mb of the run up to each line, as the job''s agent counts it from what it measures every 30 s, so with the peaks between two lines (CERN RMEMMAX). Where a line does not say it as a number: the greater of the value before and rss_mb. NULL: written before this column was there'),
    ('virtual_max_mb', 'The greatest virtual_mb of the run up to each line, as the job''s agent counts it from what it measures every 30 s, so with the peaks between two lines (CERN VMEMMAX). Where a line does not say it as a number: the greater of the value before and virtual_mb. NULL: written before this column was there'),
    ('disk_max_mb', 'The greatest disk_mb of the run up to each line, as the job''s agent counts it from what it measures every 30 s, so with the peaks between two lines (CERN DISKMAX). Where a line does not say it as a number: the greater of the value before and disk_mb. NULL: written before this column was there')
  ) AS known (name, says) JOIN pg_attribute a ON a.attrelid = 'trace_usage'::regclass AND a.attname = known.name
  WHERE col_description(a.attrelid, a.attnum) IS DISTINCT FROM known.says LOOP
    EXECUTE format('COMMENT ON COLUMN trace_usage.%I IS %L', one.name, one.says);
  END LOOP;
EXCEPTION WHEN lock_not_available OR insufficient_privilege THEN
  IF to_regclass('trace_usage') IS NULL THEN RAISE; END IF;
  RAISE NOTICE 'the comments of trace_usage are not brought up to date this time: %', SQLERRM;
END
$$;

-- Ours: the text of each job's trace, masked and packed with a dictionary (docs/decisions/0013), and the dictionaries. CERN
-- keeps a trace for 5 days. Made here, empty, so that they are there before the first row, as whoever loads them wants it. The
-- fetcher writes a row in every statement that writes a row of trace, once there is a dictionary, and deletes none; a
-- dictionary is made by hand (make trace-text-dictionary), gets the next number, and is never changed or removed. packed is
-- packed already: PostgreSQL is not to try again. Where these tables cannot be made, or their comments not written, the step
-- goes on: a text is not worth the fetcher's start. The comments in a block of their own: what fails there takes no table
-- away again.
DO $$
BEGIN
  IF to_regclass('trace_text_dictionary') IS NULL THEN
    CREATE TABLE trace_text_dictionary (
      dictionary integer PRIMARY KEY,
      words bytea NOT NULL,
      made_at timestamptz NOT NULL,
      packed_mean real
    );
  END IF;
  IF to_regclass('trace_text') IS NULL THEN
    CREATE TABLE trace_text (
      job_id bigint PRIMARY KEY,
      dictionary integer NOT NULL REFERENCES trace_text_dictionary,
      packed bytea NOT NULL,
      md5 text NOT NULL
    );
    ALTER TABLE trace_text ALTER COLUMN packed SET STORAGE EXTERNAL;
  END IF;
EXCEPTION WHEN OTHERS THEN
  RAISE WARNING 'the tables of the texts of the traces are not made: %', SQLERRM;
END
$$;

-- A comment locks its table: written only where it is missing or says something else.
DO $$
DECLARE
  one record;
BEGIN
  SET LOCAL lock_timeout = '2s';
  FOR one IN SELECT known.* FROM (VALUES
    ('trace_text', NULL, 'The text of a job''s trace, masked of what gives access to something, without the lines that trace_usage gives back where that is written. One row a job, written with every write of its row of trace. An empty text: nothing was left, or the database would not take it. The line "text not kept: could not be made" or "text withheld: KIND" stands for one that is not kept'),
    ('trace_text', 'job_id', 'As in trace and job_info'),
    ('trace_text', 'dictionary', 'The dictionary that packed is packed with: trace_text_dictionary'),
    ('trace_text', 'packed', 'The text in UTF-8, at most 524,288 bytes (of a longer one the beginning and the end), as zlib with words as its preset dictionary (RFC 1950; Java''s Deflater, Python''s zlib.decompressobj(zdict=words))'),
    ('trace_text', 'md5', 'Of the unpacked bytes, in hex'),
    ('trace_text_dictionary', NULL, 'The dictionaries of trace_text, made by hand from masked texts, without the names of persons, machines and jobs. None is changed or removed'),
    ('trace_text_dictionary', 'dictionary', 'Its number: a new one is one above the last'),
    ('trace_text_dictionary', 'words', 'The preset dictionary of zlib, the most frequent pieces at its end'),
    ('trace_text_dictionary', 'made_at', 'When it was made'),
    ('trace_text_dictionary', 'packed_mean', 'The bytes a text took packed with it in the mean, on the later texts of those it was made from. NULL: not known. More in operation says that CERN''s texts have changed, and a new one is due')
  ) AS known (relation, name, says)
  LOOP
    IF one.name IS NULL AND obj_description(one.relation::regclass) IS DISTINCT FROM one.says THEN
      EXECUTE format('COMMENT ON TABLE %I IS %L', one.relation, one.says);
    ELSIF one.name IS NOT NULL AND (SELECT col_description(attrelid, attnum) FROM pg_attribute WHERE attrelid = one.relation::regclass AND attname = one.name)
        IS DISTINCT FROM one.says THEN
      EXECUTE format('COMMENT ON COLUMN %I.%I IS %L', one.relation, one.name, one.says);
    END IF;
  END LOOP;
EXCEPTION WHEN OTHERS THEN
  RAISE WARNING 'the comments of the tables of the texts are not brought up to date this time: %', SQLERRM;
END
$$;

-- Ours: the names MonALISA gives the sites, which job_info.site has, as MLClient writes it, and job_counts.site. A trace
-- names the computing element that the job ran on, ALICE::FZK::HTC, from which no rule gives the site, FZK_HTC: so the
-- fetcher looks it up here when it writes a trace, and an element that is not here gives NULL, not a guess.
-- docs/operations/job-details-fetcher.md says how to add one. Rows are added where they are missing and never changed: one
-- corrected by hand stays. From jobs that ran once, 2026-12-27.
CREATE TABLE IF NOT EXISTS site_names (
  trace_site text PRIMARY KEY,
  site text NOT NULL
);

-- A comment locks its table: only where there is none yet.
DO $$
BEGIN
  IF obj_description('site_names'::regclass) IS NULL THEN
    COMMENT ON TABLE site_names IS
      'The site of each computing element, by the name MonALISA gives it, as in job_info.site and job_counts.site. trace_site is trace.site';
  END IF;
END
$$;

-- Only the missing ones: an insert of a name that is there waits for whoever is changing its row at the moment.
INSERT INTO site_names (trace_site, site)
SELECT * FROM (VALUES
  ('ALICE::Bari::HTC', 'Bari_HTC'),
  ('ALICE::BdREN::LCG', 'BdREN'),
  ('ALICE::Birmingham::LCG', 'Birmingham'),
  ('ALICE::CBPF::LCG', 'CBPF'),
  ('ALICE::CCIN2P3::HTC', 'CCIN2P3_HTC'),
  ('ALICE::CCIN2P3::HTC_2', 'CCIN2P3_HTC_2'),
  ('ALICE::CERN::Altaria', 'Altaria'),
  ('ALICE::CERN::CERN-AURORA', 'CERN-AURORA'),
  ('ALICE::CERN::CERN-CORONA', 'CERN-CORONA'),
  ('ALICE::CERN::CERN-MIRAGE', 'CERN-MIRAGE'),
  ('ALICE::CERN::CERN-PULSAR', 'CERN-PULSAR'),
  ('ALICE::CERN::CERN-SIRIUS', 'CERN-SIRIUS'),
  ('ALICE::CERN::CERN-TRITON', 'CERN-TRITON'),
  ('ALICE::CERN::CERN-ZENITH', 'CERN-ZENITH'),
  ('ALICE::CERN::Capella', 'Capella'),
  ('ALICE::CERN::EPN', 'EPN'),
  ('ALICE::CERN::EPN_MI100', 'EPN_MI100'),
  ('ALICE::CERN::Eevee', 'Eevee'),
  ('ALICE::CERN::Eevee_ARM64', 'Eevee_ARM64'),
  ('ALICE::CERN::Nemesis', 'Nemesis'),
  ('ALICE::CERN::Pandora', 'Pandora'),
  ('ALICE::CERN::Pikachu', 'Pikachu'),
  ('ALICE::CERN::Yerevan', 'Yerevan'),
  ('ALICE::CNAF::CNAF-DUE', 'CNAF-DUE'),
  ('ALICE::CNAF::CNAF_ARM', 'CNAF_ARM'),
  ('ALICE::CNAF::LCG', 'CNAF'),
  ('ALICE::DCSC_KU::ARC', 'DCSC_KU'),
  ('ALICE::FZK::ARM64', 'FZK_ARM64'),
  ('ALICE::FZK::HTC', 'FZK_HTC'),
  ('ALICE::FZK::HTC_2', 'FZK_HTC_2'),
  ('ALICE::GRIF_IPNO::IJCLAB', 'GRIF_IPNO_IJCLAB'),
  ('ALICE::GRIF_IRFU::LCG', 'GRIF_IRFU'),
  ('ALICE::GSI::GSI', 'GSI'),
  ('ALICE::HIP::SLURM', 'HIP'),
  ('ALICE::Hiroshima::LCG', 'Hiroshima'),
  ('ALICE::IHEP_CN::LCG', 'IHEP_CN'),
  ('ALICE::ISS::ARC', 'ISS'),
  ('ALICE::JINR::LCG', 'JINR'),
  ('ALICE::KFKI::LCG', 'KFKI'),
  ('ALICE::KISTI_GSDC::LCG', 'KISTI_GSDC'),
  ('ALICE::Kolkata::LCG', 'Kolkata'),
  ('ALICE::Kosice::LCG', 'Kosice'),
  ('ALICE::LBL::Perlmutter', 'Perlmutter'),
  ('ALICE::LBL_HPCS::HPCS', 'LBL_HPCS'),
  ('ALICE::LBL_HPCS::HPCS_Lr', 'HPCS_Lr'),
  ('ALICE::LBL_HPCS::LBL_AFP', 'LBL_AFP'),
  ('ALICE::Legnaro::LCG', 'Legnaro'),
  ('ALICE::NIHAM::PBS', 'NIHAM'),
  ('ALICE::NIKHEF::LCG', 'NIKHEF'),
  ('ALICE::NIPNE::ARC', 'NIPNE_ARC'),
  ('ALICE::ORNL::ORNL', 'ORNL'),
  ('ALICE::Oxford::ARC', 'Oxford'),
  ('ALICE::Poznan::ARC', 'Poznan_ARC'),
  ('ALICE::Prague::LCG', 'Prague'),
  ('ALICE::RAL::LCG', 'RAL'),
  ('ALICE::SARA::LCG', 'SARA'),
  ('ALICE::SNIC::SLURM', 'SNIC'),
  ('ALICE::SUT::LCG', 'SUT'),
  ('ALICE::SaoPaulo::LCG', 'SaoPaulo'),
  ('ALICE::SaoPaulo::LCG_HTC', 'SaoPaulo_HTC'),
  ('ALICE::Strasbourg_IRES::LCG', 'Strasbourg_IRES'),
  ('ALICE::Torino::Torino-HTC', 'Torino-HTC'),
  ('ALICE::Tsukuba::LCG', 'Tsukuba'),
  ('ALICE::UNAM::LCG', 'UNAM'),
  ('ALICE::UPB::LCG', 'UPB'),
  ('ALICE::UiB::SLURM', 'UiB_LHC'),
  ('ALICE::Vienna::HTC', 'Vienna_HTC'),
  ('ALICE::ZA_CHPC::ZA_CHPC', 'ZA_CHPC')
) AS known (trace_site, site)
WHERE NOT EXISTS (SELECT FROM site_names there WHERE there.trace_site = known.trace_site)
ON CONFLICT (trace_site) DO NOTHING;
