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
| **one row a job, a list for each quantity** | one row to write and to replace, as in `trace`; a reader takes the lines apart with [`unnest`](https://www.postgresql.org/docs/16/functions-array.html) |

**Decision.** `trace_usage`, one row a job: `run_seconds`, `core_seconds`, `cpu_percent`, `cpu_seconds`, `memory_percent`, `rss_mb`, `virtual_mb`, `disk_mb`. All lists of a row have one length and order, and no list and no value is NULL (the three added later: below). No foreign key: rows are deleted table by table. A change of a name or a type needs a word with whoever reads it.

- **Two kinds of seconds.** CERN's RUNTIME, our `core_seconds`, is not the time of a clock: it is the time since the job's start **multiplied by the job's cores** (read in `MonitoredJob` of JAliEn's `apmon.jar`), and CPUUSAGE, our `cpu_percent`, is CPU time in percent of it. So `run_seconds` is our own: the time at which the central services got the line, less that of the run's change to STARTED, or of its first line where there is no such change. **`trace.wallTime` is core-seconds, too,** and was since V1: of the DONE jobs of two days in `landing`, `wallTime` by the seconds of the clock was 1.00, 2.01, 8.01 and 16.02 for jobs of 1, 2, 8 and 16 cores (467,403, 296,026, 270,321 and 4,293 jobs), and `cpuTime` by `wallTime` was exactly their CPU percentage. For 64 requested cores it was 39, so dividing by `requestedCPUs` does not always give the time.
- **Every write of a row of `trace` writes its row here,** in one statement, with [data-modifying statements in `WITH`](https://www.postgresql.org/docs/16/queries-with.html), for exactly the rows of `trace` that the [upsert returns as written](https://www.postgresql.org/docs/16/sql-insert.html): both or neither, and left alone with it. Where the trace has no line of the course the lists are empty, so "no line" and "never looked at" are two things. **Nothing is deleted:** whoever loads the table further goes by what was written and never sees a deletion, so a deleted row would live on there with the course of the earlier run.
- **Never at the cost of a row of `trace`.** What the database refuses with its course is written with empty lists, and if it refuses that too, without a row here. A table that is missing, may not be written or refuses even the empty row stops no trace: they are written without, and the table is tried again after a minute. A warning tells.
- **The lists go as text:** for each column one array of [array literals](https://www.postgresql.org/docs/16/arrays.html), cast in the statement. The statement hands over its other columns as plain arrays already; an array of arrays would need lists of one length, and `unnest` would take it apart into its values.
- **Only the last run.** Lines before the last resubmission or the last assignment to a computing element are of an earlier one, and so are lines before a fall of the core seconds, and lines from more than a minute before the run changed to STARTED. A fall counts only between lines more than 10 s apart, or to less than half: two of CERN's servers, whose clocks differ, can stamp two lines of one run the wrong way round.
- **Only whole lines.** Any user of the Grid can write a line that looks like one of the agent's: a line counts with exactly its 15 fields, each of the seven we keep a number of digits that the database takes. At most the last 1,100 lines of a run are kept: a week at one every 10 minutes is 1,008.

**What it costs,** measured on PostgreSQL 16 with `fsync` and `full_page_writes` on, with made-up traces and the fetcher's own classes (2026-12-27):

| Lines in the course | Bytes a row, with key and TOAST | WAL more for a trace written | ... when it replaces one |
|---|---|---|---|
| none: empty lists | 177 | 283 | 535 |
| 1 | 277 | 379 | 760 |
| 15 | 780 | 828 | 1,634 |
| 65, the most seen | 2,485 | 2,559 | 5,059 |
| 1,100, the limit | 39,444 | 35,513 | 70,339 |
| **20,000 traces of made-up lengths**, 16.4 lines in the mean | **779** | **883** | **1,733** |

Beside it, the row of `trace` is some 220 bytes, and writing it with its flag some 840 bytes of WAL, 1,180 where it replaces one. So a million traces a day are 0.8 GB a day in `landing` and 0.9 GB of WAL.

| Jobs in one statement | Median without | with the course |
|---|---|---|
| 1 | 3.4 ms | 3.6 ms |
| 25 | 7.2 ms | 9.4 ms |
| 500 | 42 ms | 81 ms |

A large statement takes nearly twice as long. 500 jobs in 81 ms are still many times what the fetcher can ask CERN for, and it is one statement as before. Reading the lines out of a trace costs the fetcher some 0.3 ms of CPU.

**The last line often repeats the one before it.** When the payload has ended, the job's agent sends once more what it measured last; so `core_seconds`, `cpu_seconds` and the rest stand still at the end while `run_seconds` goes on. In 9 of 250 real traces (27 December 2026) that made more than 5% at the last line; the three looked at were jobs that had failed. Cores used are therefore `core_seconds` by `run_seconds` between two lines that differ, not at the last one.

**The CPU time does not always begin at 0.** Found on the first real rows, 27 December 2026: 1,328 jobs at four sites whose first line had more CPU time than their cores could have given. JAliEn (4f06bf5) takes a job's CPU time from its control group as an absolute number; `CgroupUtils.cleanupCgroups` ends the processes by `cgroup.kill` and leaves the group, and the names `JobAgent_<n>` come again in every pilot. 655 of them began 0 to 6 seconds above the last CPU time of an earlier job on their host, against 159 to 222 by chance. We keep the numbers as they are and say so in the columns' comments: whoever wants a job's own CPU time takes the last value less the first.

**Consequences**

- A job's course is there only after it has ended and its trace is read. Who needs it while the job runs needs MonALISA.
- A job that the agent never watched has a row with empty lists. `make verify` says which share of the last day's traces have a row, and of those how many are empty.
- Traces written before this have no row, and stay without one, also when they are confirmed; CERN has their traces for 5 days only.
- With `fetcher.usage: false` the table is not touched: a row that stays there can be of an earlier run than its `trace`, until an `UPDATE` empties it ([runbook](../operations/job-details-fetcher.md#the-course-of-cpu-memory-and-disk)).
- Nothing deletes from `trace_usage` yet: it grows until the retention of `landing` knows it.

## The greatest of memory and disk

2026-12-27, added the same day.

**Situation.** The agent measures every 30 seconds and writes a line every 10 minutes, so the peak between two lines is in no line's memory or disk. It is in three fields of the line that we dropped: `RMEMMAX`, `VMEMMAX` and `DISKMAX`, the greatest so far. On 340 real traces the peak of the memory was, at the end of a job, more than 10% above the greatest value we had kept in 80 of 339 jobs, by 42% at the 90th percentile and 3.3 times at the 99th; of the disk, in 57 of 279. `trace.maxRSS` and `maxVirt` are the greatest of the lines, too low by as much.

**Decision.** Three more lists in `trace_usage`, `rss_max_mb`, `virtual_max_mb` and `disk_max_mb`, one value a line like the others. `trace.maxRSS` and `maxVirt` stay as MLClient writes them; their comments say what they are.

- **NULL, and no default.** NULL says that a row was written before these columns were there; every row written since has lists, empty where the trace has no line. So it was agreed with those who load the table, and tried by them: a default would hold jobs back in their retention. The same for every later column.
- **A line counts whatever these three fields say,** as before. Where one is no number that the database takes (CERN leaves a field empty where it does not know it, and any user can write such a line), the greater of the value before it and the line's own memory or disk stands in the list. A number is kept as it comes.
- **The step that adds them fails rather than go on without them:** the fetcher's statement would be refused, and no course written. As for `job_info`, it waits 2 seconds for the table, five times, and says who holds it.

**What it costs,** measured as above (PostgreSQL 16, `fsync` and `full_page_writes` on, made-up traces, the fetcher's own classes), before and with the three lists:

| Lines in the course | Bytes a row, with key and TOAST | WAL more for a trace written | ... when it replaces one |
|---|---|---|---|
| none | 177, 218 | 283, 323 | 536, 617 |
| 1 | 277, 362 | 379, 459 | 732, 888 |
| 15 | 780, 1,058 | 828, 1,077 | 1,634, 2,126 |
| 65 | 2,487, 2,816 | 2,561, 2,960 | 5,059, 5,821 |
| 1,100 | 39,444, 42,435 | 35,519, 38,144 | 70,341, 75,536 |
| **20,000 traces of made-up lengths** | **778, 1,015** | **883, 1,116** | **1,733, 2,192** |

So a row is some 30% larger: of the 0.46 GB a day measured in operation, some 0.6, and 0.2 GB more of WAL for a million traces.

The statement, median of each of three runs in turns, with the course before and with the three lists: for 1 job 3.7 to 5.0 ms and 3.7 to 4.3 (no difference to be seen), for 25 jobs 9.1 to 10.1 and 10.5 to 11.8, for 500 jobs 84 to 106 and 99 to 121. The machine was shared, hence the spread. Reading the lines out of a trace takes some 0.36 ms of CPU, before 0.3.

**Consequences**

- Courses written before have NULL there for good: CERN keeps a trace for 5 days, and none is read again for this.
- A release from before, taken back to, leaves the three lists of a row that it replaces as they are, of the earlier run ([runbook](../operations/job-details-fetcher.md#the-course-of-cpu-memory-and-disk)).
