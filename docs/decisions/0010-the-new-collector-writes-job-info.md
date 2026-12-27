# 10. The new collector writes job_info

2026-12-27, accepted.

**Situation.** The only thing MLClient still does that anything here needs is to write `job_info`, from which the fetcher takes its work. MLClient hears of a running job every two minutes and moves `last_update` each time, so the fetcher takes a job that has been silent for five minutes to have ended. The new collector hears every change of status ([decision 6](0006-job-numbers-from-the-status-stream.md)) and nothing in between: a job that runs for hours is silent all that time.

**How the fetcher learns of an end.** The usual way is to hand the end on as an event into a work queue, written in the transaction that records it ([transactional outbox](https://microservices.io/patterns/data/transactional-outbox.html); in PostgreSQL a queue table read with [`SKIP LOCKED`](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE)). We stay with asking `job_info` what is missing: the changed `last_update` of a row already is the event; an end that the stream does not tell has to be found by asking anyway; and a queue would be a second record of the work, to be kept in step with the table through restarts and failovers. A column for the time of the last final change was not needed either.

**Decision.** With `JOB_INFO=on` (off by default) the collector writes `job_info` in the statement that adds the changes (`src/JobInfo.java`): the jobs of what `ON CONFLICT DO NOTHING RETURNING` has really added go on into `job_info` ([data-modifying `WITH`](https://www.postgresql.org/docs/current/queries-with.html#QUERIES-WITH-MODIFYING)), one row for each and in the order of `job_id` ([`ON CONFLICT`](https://www.postgresql.org/docs/current/sql-insert.html#SQL-ON-CONFLICT) may not touch a row twice). Of two collectors only the first touches a row, and a repeat after a failover touches none.

**What `job_info` has now**

| | From MLClient | From the new collector |
|---|---|---|
| which jobs | those that report their CPU use | those with a change that says they have started or were on a machine: STARTED, RUNNING, SAVING, or a final status with a host. A job that never ran has no row |
| `last_update` | when the last report was written, every two minutes while it runs | when the last change of status was written, by the database's clock. Every change of a job that has a row moves it, also after a new start. **It stands still while a job runs** |
| `site` | the site of the job's **first** report | the site of the job's **last** run, by MonALISA's name for it (below). NULL until the trace is read |

`last_update` has no time zone, so the sessions that write it and compare it have to agree on one. Both programs set theirs to UTC with a statement on every new connection, and `make` asks in UTC. The options of a login are not enough: the JDBC driver sends the Java machine's zone when it connects ([pgJDBC](https://github.com/pgjdbc/pgjdbc/blob/REL42.4.0/pgjdbc/src/main/java/org/postgresql/core/v3/ConnectionFactoryImpl.java)), and PostgreSQL applies that after the options ([`process_startup_options`](https://github.com/postgres/postgres/blob/REL_16_STABLE/src/backend/utils/init/postinit.c)). MLClient's image sets no zone, so its sessions are in UTC.

So `site` may be NULL; the step before the fetcher starts lets it, and makes the tables where MLClient never was.

**Two meanings of `site`.** Rows from before this change keep the site of the FIRST run, as MLClient wrote it. From then on the fetcher writes the site of the LAST run whenever it writes a trace, whoever made the row. So a row whose trace is read for the first time, or again after another run, has the last run's site; a row that is not touched keeps the first's. For a job that ran once the two are the same.

**The name of a site** cannot be computed from the trace. A trace names the computing element the job ran on, `ALICE::CERN::CERN-MIRAGE`, `ALICE::FZK::HTC`; the site is `CERN-MIRAGE`, but `FZK_HTC`. What follows the last `::` is the site for 65% of the jobs only, and no other rule by the name gives all. So the fetcher looks the element up in a table, `site_names`, which the same step makes and fills, 68 elements at first. They were compared on 2026-12-27 with an independent list from 3.12 million jobs: the same for the 67 that have evidence there, and BdREN is MonALISA's name. A trace that names no element leaves `site` as it is. An element that the table does not have gives NULL, not a guess; `make verify` names them, and [the runbook](../operations/job-details-fetcher.md#the-site-of-a-job) says how to add one. `site` is so spelled as MLClient and CERN's counts (`job_counts.site`) spell it.

**The changes come first.** Somebody who holds `job_info`, or a table that is gone or not ours, is found within a second by a `LOCK TABLE ... IN ROW EXCLUSIVE MODE` before the statement; the statement itself waits for locks as long as the changes alone do, as it may have to wait for the other collector. If the `LOCK TABLE` fails, or the statement fails and the changes alone succeed, it was `job_info`: the changes are written without it, the jobs that have run among those this pod has added are remembered (a million at most, more than five hours at 50 a second), and `job_info` is tried every ten seconds. A wait for a lock that does not name `job_info`, and a statement that has run out of its time, are taken for the changes' own trouble and tried again as a whole; of a deadlock the statement is tried once more at once. What is owed is written a portion at a time, when no full batch of changes waits and not on the way to the end, and waits for no lock longer than a second. A collector that ends meanwhile loses what it remembers; such a job gets its row with its next change. An end that names no host, of a job that has its row, moves nothing if it comes while `job_info` cannot be written, and is found by the hourly question.

**The fetcher.** A job whose end the stream has told has a new `last_update`, and is asked about after five minutes of silence, as before. A running job is silent, too. Where MLClient is off the chart gives the fetcher `RUNNING_ASK_SECONDS=3600`: once the status of a silent job has been read since its last report and is not final, it is left alone for that long. For that a confirmed status of such a job is written, too. It is in the database, so a new fetcher knows it as well. Without it, repeats after 1, 2, 4 minutes and so on, about running jobs that are known to run, would have outgrown the 250 jobs a second that the status question takes at most.

**While MLClient runs the fetcher asks as before**, after 1, 2, 4 minutes and so on: MLClient's reports stop when a job ends, and often before, so a job that has been silent for five minutes and is seen to run may end a minute later without another word (`tests/test_checks.py`). The setting goes with the switch, not with the row: once MLClient is off, the jobs whose rows it made are treated like all others, and the stream tells their ends.

Measured with `tests/test_backlog.py`: 200,000 jobs running and silent, 50 starting and 50 ending a second, 120 requests a second over 8 connections, in real time. A running status read at most an hour before:

| | Without the hour | With it |
|---|---|---|
| jobs asked about their status a second (250 is the most) | 250 | 150 |
| an ended job, silent: its status asked after (median, most) | 6.8 s, 15.9 s | 2.9 s, 7.7 s |
| its trace there after | 10.2 s, 19.8 s | 9.3 s, 13.6 s |
| the database's time on that look | 8% | 5% |

Without the hour it was the first round over the running jobs only; their repeats come on top.

**What is lost**

- `monitor_s_*`, the CPU use of each job over time, which MLClient kept for some hours. Nobody here reads it.
- `job_info` no longer says that a job is still alive: whoever took `last_update` for that has to look at `status`, which is at most an hour and five minutes old.
- An end that the stream does not tell, of a job whose last change is more than a day old, is not found: the fetcher asks about a job for a day after its last report, which the nightly load counts on. `make verify` counts the jobs that have dropped out like that.

**Consequences.** MLClient can be switched off ([how](../operations/collector.md#in-mlclients-place)), and switched on again: both write `last_update`, and neither harms the other's rows.
