# How it works

## The two programs

**The collector** subscribes to MonALISA, which pushes the measurements of running jobs. From each it takes the job's number and site and writes one row per job into `job_info`; every later event only moves `last_update`. That is how we learn that a job exists.

**The job details fetcher** looks into the database every 5 seconds for jobs that lack something, and asks JAliEn for it: the description as soon as a job appears, the status once it has been silent for 5 minutes, the trace once it has ended.

They share nothing but the database. Either can be stopped, restarted or replaced without the other.

## Rules both keep to

| Rule | Why |
|---|---|
| **The database is the only memory.** No queue on disk, no state of their own | a restart or a failover of the database loses nothing that cannot be asked again |
| **A row and its flag are written together, or not at all** | a job never looks complete without being so |
| **Only the collector writes `last_update`** | whoever loads the data further uses it to find what was lost in a failover |
| **What comes from CERN is stored as it came** | interpretation belongs to whoever reads it; a mistake here could not be repaired later |
| **One copy of each** | two fetchers would double the load on CERN; a lock in the database lets only one of them ask |
| **Judge them by the rows, not by their own word** | a dead collector has reported "queue 0, 0 ms" |

## Tables

| Table | One row is | Written by |
|---|---|---|
| `job_info` | a job: `job_id`, `site`, `last_update`, `status`, `job_submit_timestamp` (**seconds**), `jdl_set`, `trace_set` | both |
| `mon_jdls` | the description of a job, as text. A job can have several; the highest `seq` is the last | fetcher |
| `trace` | what a job used: times (**milliseconds**), CPU, memory, host | fetcher |

The MonALISA library also keeps tables of its own (`monitor_s_*`: the CPU use of each job, for some hours).

## Known limits

- The collector in operation hears only of jobs that report their CPU use (`instant_cpu_usage`). How many never do is not known yet.
- Its `last_update` is the time of the write, not of the event.
- A failed job that is started again keeps the trace of its first run.
