# How it works

## The two programs

**The collector** subscribes to MonALISA, which pushes the measurements of running jobs. From each it takes the job's number and site and writes one row per job into `job_info`; every later event only moves `last_update`. That is how we learn that a job exists.

**The job details fetcher** looks into the database every 5 seconds for jobs that lack something, and asks JAliEn for it: the description as soon as a job appears, the status once it has been silent for 5 minutes, the trace once it has ended. A job of the new collector's that is seen to run is left alone for an hour, unless it reports. It asks at most 200 times a second, and 120 a second on average over a day ([decision 8](decisions/0008-the-limit-is-a-mean.md)).

They share nothing but the database. Either can be stopped, restarted or replaced without the other.

With an OTLP endpoint set the programs also send **paths**, traces of OpenTelemetry: the fetcher for one question to CERN where its time went and why it failed, the new collector for each batch it writes and for each rare thing ([decision 14](decisions/0014-paths-by-opentelemetry.md)).

A job can be started again under the same number. So one that reports after its trace was read is asked about once more, and the trace of its last run replaces the earlier one ([decision 9](decisions/0009-read-a-trace-again.md)).

A trace also says how the job's use of CPU, memory and disk went, a line every 10 minutes. The fetcher writes those of the last run into `trace_usage`, in the statement that writes the row of `trace`: every write of one writes the other ([decision 11](decisions/0011-the-course-of-cpu-memory-and-disk.md)).

CERN deletes a trace after 5 days. The fetcher keeps its text in `trace_text`, in the same statement: masked of what gives access to something, without what `trace_usage` gives back, and packed with a dictionary that somebody has made of such texts ([decision 13](decisions/0013-the-text-of-the-traces.md)).

## The new collector

It takes the old collector's place ([decision 4](decisions/0004-replace-the-inherited-collector.md)). It is on trial beside it since 2026-12-25; `collector.enabled` is off unless someone turns it on, and nothing loads its table further yet. With `JOB_INFO=on` it also writes `job_info`, so that the old one can go ([decision 10](decisions/0010-the-new-collector-writes-job-info.md)).

**What it does.** CERN's central service reports every change of status of every ALICE job to MonALISA ([decision 6](decisions/0006-job-numbers-from-the-status-stream.md)). The program subscribes to that and adds each change as one row to `job_status_changes`. A row is never updated.

```mermaid
flowchart LR
  ML[MonALISA] -- every change of status --> S[StatusStream<br/>checks, joins halves]
  S --> Q[Changes<br/>queue in memory]
  Q -- batches of up to 5,000 --> T[(job_status_changes)]
```

**Two of it always run.** A new subscription gets the last 5,000 changes first, and nothing older: some 3 minutes in a quiet night, 20 seconds at 250 changes a second. One program alone therefore cannot close its own gap. Two run side by side, a rolling update starts the new one before the old one ends, and both write the same rows.

| Rule | Why |
|---|---|
| **A repeat changes nothing.** The key is (`job_id`, `status_time`, `status_id`: CERN's number of the status), and a batch is sorted by it | the history after a start, a second collector and a write whose outcome is unknown are then all harmless. In the same order, two writers cannot lock each other out |
| **A change leaves the memory when it is committed** | whatever the database does, it is written again, for ever, after waits of 1 to 10 seconds |
| **What was committed in the last five minutes is written again after the connection has broken** | an asynchronous replica that takes over may not have had it yet. It says how many rows had been missing |
| **A row the database refuses is found by halving the batch** | it is counted and logged; it does not stop the others. A batch of which every row is refused is the table's fault: nothing is given up |
| **Nothing is guessed** | the history has job and status in results of their own, tied only by time, node and farm. They are joined once the whole history is there, and only where as many jobs as statuses share the three and all the statuses are one (a job that is split gives its parts one status in one millisecond); the oldest millisecond, where the 5,000 are cut off, is left out. A wrong row would stay for ever |
| **What stays ambiguous is looked for in the table** | the other collector has it mostly. What the table lacks is counted (`changes_unresolved_total`), logged and alerted: it is missing |
| **The library changes nothing and adds nothing** | by default it puts "now" for a time more than a day old or a minute ahead, and subscribes a filter of its own: its settings switch that off. Results of other clusters are left out |
| **A full memory drops the newest** | the older ones cannot be got again; the other collector may have the newest |
| **Only a change newer than all before breaks a silence** | the history that comes with a new proxy is no sign that anything is heard |
| **Silence, while the table gets newer changes, is deafness: another proxy at once** | a subscription that is lost gives no error. The other collector's rows tell. Then every minute |
| **Silence with nothing newer in the table is waited out for 2 to 4 minutes** | CERN may be silent, or both deaf. By chance, so that the two do not act in the same second |
| **Only after 15 to 20 minutes of silence does it end** | a new Java machine may help where the library does not. Longer than the 10 minutes after which Kubernetes forgets its back-off |
| **A gap that cannot be closed is told** | if a history begins after the newest change that was there before it, what lies between is lost: counted (`gap_seconds_total`), logged, alerted |
| **A call to the database that hangs is broken off after 60 s** | a write into a dead connection waits in the kernel, for up to a quarter of an hour |
| **The library's settings file is written once, with the subscription in it** | the library watches the file, and when it changes it drops every subscription that is not in it |

**The table.** One partition a day (UTC), made before it is needed and attached, so that nobody who reads or writes is held up; old days are dropped whole ([PostgreSQL on partitioning](https://www.postgresql.org/docs/current/ddl-partitioning.html)). `seq` is for whoever loads the rows further: it has gaps, and with two writers a smaller number can become visible after a larger one, so whoever reads by it looks back a minute.

**What it takes.** Measured live on 2026-12-25: 40 to 60 changes a second in that night, so 4 to 5 million rows a day, at 170 bytes a row with both indexes; 130 to 220 MB of Java heap in the first hours. **MonALISA's library keeps what it hears in memory,** up to five sixths of the heap unless told otherwise: 0.2.0 and 0.3.0 grew by some 50 MB an hour until it threw old values away. Since then a setting limits it to 65,536 values, some 13 MB (`lia.Monitor.Store.MemoryBufferSize`). Measured without a network, with a heap of 70% of 1 GiB: 2,000,000 changes that wait for the database take about 200 MiB of it and the whole process at most 605 MiB, or 661 MiB while it writes them, which took 107 s. So `MAX_CHANGES_IN_MEMORY` of 2,000,000 fits; the chart gives the pod 1.5 GiB, for the library's buffers, which that measurement did not have.

**CERN's counts.** Besides the changes it keeps the numbers that MonALISA publishes every two minutes, in `job_counts`, with views by the hour, the day and the set ([decision 7](decisions/0007-cerns-counts-of-jobs.md)). `JobCounts` takes their results before `StatusStream` sees them, joins the values of a site and time, and hands over only sets that nothing shows to be a part; `JobsWriter` writes them with `JobCountsTable` once a minute, when no change is left waiting. Whatever fails with them, the changes go on. `COUNTS=off` turns them off.

**job_info**, with `JOB_INFO=on`. The statement that adds the changes writes, of those it has added, the jobs into `job_info`: a row for a job that has started or was on a machine, a new `last_update` for any change of a job that has one. Both or neither, and of two programs the first only. If `job_info` cannot be written, the changes go on alone; the jobs wait in memory and are written when it can (`JobInfo`).

**In the program.** `JobsCollector` puts the parts together and watches for silence. `StatusStream` takes the library's results, `Changes` is what waits, `JobsWriter` writes it with `JobStatusTable`, `CollectorMetrics` reports. Only `MonalisaSource` touches the library's client, and no test starts it: the tests give results through the same interface, `Source`.

## Rules both keep to

| Rule | Why |
|---|---|
| **The database is the only memory.** No queue on disk, no state of their own | a restart or a failover of the database loses nothing that cannot be asked again |
| **A row and its flag are written together, or not at all** | a job never looks complete without being so |
| **Only a collector writes `last_update`** | whoever loads the data further uses it to find what was lost in a failover |
| **What comes from CERN is stored as it came** | interpretation belongs to whoever reads it; a mistake here could not be repaired later |
| **One copy of each** | two fetchers would double the load on CERN; a lock in the database lets only one of them ask. The new collector is the exception, below: it asks nobody anything |
| **Judge them by the rows, not by their own word** | a dead collector has reported "queue 0, 0 ms" |

## Tables

| Table | One row is | Written by |
|---|---|---|
| `job_info` | a job: `job_id`, `site`, `last_update`, `status`, `job_submit_timestamp` (**seconds**), `jdl_set`, `trace_set`; the fetcher's own `status_read_at`, `trace_read_at`: as of when the status and the trace are; and `resubmissions`, `error_code`, `priority`, `price`, what CERN's queue says of it with its status ([decision 12](decisions/0012-what-cerns-queue-says-of-a-job.md)) | MLClient, or the new collector with `JOB_INFO` on; and the fetcher |
| `mon_jdls` | the description of a job, as text. A job can have several; the highest `seq` is the last | fetcher |
| `trace` | what a job used: times (**milliseconds**), CPU, memory, host | fetcher |
| `trace_usage` | how that went in the job's last run: a list each of the seconds, the core seconds, CPU, CPU time, memory and disk, and of the greatest memory and disk so far, one value for each line of the trace, none where it has no line. Its columns and units are documented in the database | fetcher, unless `fetcher.usage` is off |
| `trace_text` | the text of a job's trace, masked, without what `trace_usage` gives back, packed: `job_id`, `dictionary`, `packed`, `md5` of the unpacked bytes. Its columns are documented in the database | fetcher, once there is a dictionary, unless `fetcher.text` is off |
| `trace_text_dictionary` | a dictionary of zlib: `dictionary`, `words`, `made_at`, `packed_mean`. Never changed or removed | a person, with `make trace-text-dictionary` |
| `job_status_changes` | one change of a job's status: `job_id`, `status`, `status_time`, `host`, `written_at`, `seq`. One partition a day | new collector |
| `site_names` | the site of one computing element, as MonALISA names it: what the fetcher makes `job_info.site` of ([decision 10](decisions/0010-the-new-collector-writes-job-info.md)) | the fetcher's first step; a person, for a new element |
| `job_counts` | CERN's counts of jobs at one time and site, or of all jobs: `at`, `site`, running, waiting, ..., and how many entered each state. Never deleted. Its columns are documented in the database | new collector |

The MonALISA library also keeps tables of its own (`monitor_s_*`: the CPU use of each job, for some hours).

`job_counts` has views `job_counts_hourly` and `job_counts_daily` (UTC; their `sets` and `sets_expected` show missing time) and `job_counts_by_set`, which gives the sites of one set, up to a millisecond apart, one `set_at`.

## Known limits

- The collector in operation hears only of jobs that report their CPU use (`instant_cpu_usage`). How many never do is not known yet.
- Its `last_update` is the time of the write, not of the event.
- A job that is started again keeps the trace of its earlier run if it is never reported again, and where CERN no longer has the trace of the later one ([runbook](operations/job-details-fetcher.md), section 7).
- The new collector keeps what waits in memory only: killed, it loses that, and gets back the last 5,000 changes. A break of both collectors, or of the database while they are restarted, that is longer than that loses changes for good.
- **A break of both is closed but for what is ambiguous.** Of a history of 5,000 changes, 25 were in a quiet hour and 688 while many jobs were being submitted. Without the other collector they are missing; how many, and when, is told.
