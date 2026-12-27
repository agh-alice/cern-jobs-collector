# 11. The course of a job's CPU, memory and disk, from its trace

2026-12-27, accepted.

**Situation.** People who study the jobs want to know how their use of CPU, memory and disk develops. Until now only MLClient heard a part of it: CPU, live, kept for some hours and read by nobody. CERN's job agent writes the whole course into the job's trace: a line when it starts to watch the job, every 10 minutes, at changes of state and at the end (JAliEn, `JobAgent.sendProcessResources`, `SEND_RESOURCES_INTERVAL`). The fetcher has that text in its hands, takes `wallTime`, `cpuTime` and `maxRSS` of it, and threw the rest away. CERN keeps a trace for 5 days. In 162 traces read on 2026-12-27 every one had such lines: 15.5 a job in the mean, 65 at most.

**Considered**

| Where from | |
|---|---|
| MonALISA, live | every 2 minutes, CPU only, only of jobs that report; 37 million values a day for the new collector to take and to keep |
| **the trace** | every 10 minutes and at changes of state; CPU, memory, CPU time, disk; every job whose trace we read; not one question more to CERN; only after the job has ended |

| Shape | |
|---|---|
| one row a line, (`job_id`, `run_seconds`, ...) | some 15 rows and their keys for each job; a later run has to delete the earlier one's rows |
| **one row a job, a list for each quantity** | one row to write, to replace and to delete, as in `trace`; a reader takes the lines apart with [`unnest`](https://www.postgresql.org/docs/16/functions-array.html) |

**Decision.** `trace_usage`, one row a job: `run_seconds`, `cpu_percent`, `cpu_seconds`, `memory_percent`, `rss_mb`, `virtual_mb`, `disk_mb`. All lists of a row have one length and order, and no list and no value is NULL. No foreign key: rows are deleted table by table. A change of a name or a type needs a word with whoever reads it.

- **The numbers are CERN's, as they are,** and two are not what their names suggest (read in JAliEn's `JobAgent` and in `MonitoredJob` of its `apmon.jar`): RUNTIME, our `run_seconds` and the `wallTime` of `trace` since V1, is the time since the start **times the job's cores**, and CPUUSAGE, our `cpu_percent`, is CPU time in percent of that: the share of the job's cores used since its start. Each column's comment in the database says so.
- **One statement** writes the flag, the row of `trace` and the row of `trace_usage` ([data-modifying statements in `WITH`](https://www.postgresql.org/docs/16/queries-with.html)): both rows or neither, and the second only for the rows of `trace` that the [upsert returns as written](https://www.postgresql.org/docs/16/sql-insert.html). So a row of `trace` that is replaced takes its course with it, or the old one goes, and one that is left alone leaves it.
- **Never at the cost of a row of `trace`.** A row that the database refuses together with its course is written without it. A table that is missing or may not be written stops no trace: they are written without, and the table is tried again after a minute.
- **The lists go as text:** for each column one array of [array literals](https://www.postgresql.org/docs/16/arrays.html), cast in the statement. The statement hands over its other columns as plain arrays already; an array of arrays would need lists of one length, and [`unnest`](https://www.postgresql.org/docs/16/functions-array.html) would take it apart into its values.
- **Only the last run.** Lines before the last resubmission or the last assignment to a computing element are of an earlier one, and so are lines before a fall of the run time.
- **Only whole lines.** Any user of the Grid can write a line that looks like one of the agent's: a line counts with exactly its 15 fields, each of the seven we keep a number of digits that the database takes. At most the last 1,100 lines of a run are kept: a week at one every 10 minutes is 1,008.

**What it costs,** measured on PostgreSQL 16 with `fsync` and `full_page_writes` on, with made-up traces and the fetcher's own classes (2026-12-27):

| Lines in the course | Bytes a row, with key and TOAST | WAL more for a trace written | ... when it replaces one |
|---|---|---|---|
| 1 | 245 | 355 | 684 |
| 15 | 659 | 748 | 1,474 |
| 30 | 1,199 | 1,190 | 2,358 |
| 65, the most seen | 2,077 | 2,176 | 4,329 |
| 1,100, the limit | 33,604 | 30,664 | 60,704 |
| **100,000 traces of made-up lengths**, 16.3 lines in the mean | **681** | **792** | **1,558** |

Beside it, the row of `trace` is some 220 bytes, and writing it with its flag some 840 bytes of WAL, 1,180 where it replaces one. So a million traces a day are 0.7 GB a day in `landing` and 0.8 GB of WAL.

| Jobs in one statement | Median without | with the course |
|---|---|---|
| 1 | 3.2 ms | 3.5 ms |
| 25 | 7.4 ms | 9.6 ms |
| 500 | 37 ms | 75 ms |

A large statement takes twice as long. 500 jobs in 75 ms are still many times what the fetcher can ask CERN for, and the statement is one as before. Reading the lines out of a trace costs the fetcher some 0.3 ms of CPU.

**Consequences**

- A job's course is there only after it has ended and its trace is read. Who needs it while the job runs needs MonALISA.
- A job that the agent never watched has no row; `make verify` says which share of the last day's traces have one.
- Rows of `trace` from before have no course, also when they are confirmed; CERN has their traces for 5 days only.
- With `fetcher.usage: false` the table is not touched: a row that stays there can be of an earlier run than its `trace`.
- Nothing deletes from `trace_usage` yet: it grows until the retention of `landing` knows it.
