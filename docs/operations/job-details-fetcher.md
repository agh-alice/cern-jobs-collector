# Runbook: the job details fetcher

MLClient ([mlclient.md](mlclient.md)), or the new collector with `JOB_INFO` on ([collector.md](collector.md)),
records in `job_info` that a job exists, and moves its `last_update` while it hears of it. Its details come from CERN's
JAliEn: the JDL (job description), the status, and the trace (the job's log). MLClient's own three loops ask
for them one at a time over one connection, about 20 a second at best, so fewer than half of the
jobs get them, hours late. This program takes the place of those loops. It asks over several
connections and writes the same rows into the same tables. Source: `src/`.

**It asks a production service of the experiment.** Begin with what MLClient's own loops ask, 15 requests a second over one
connection, and go up in steps, each decided by what the one before has shown (section 4).

## 1. What it does

| When | Question to CERN | Then |
|---|---|---|
| a job appears in `job_info` | its JDL | row in `mon_jdls`, `jdl_set` |
| a job has not reported for 5 minutes | the status of up to 500 jobs at once (`GetPS`), every 15 seconds; every 2 while a full question of jobs waits for its turn | `status`, `job_submit_timestamp`, `status_read_at`, and [what else CERN's queue says of it](../decisions/0012-what-cerns-queue-says-of-a-job.md): `resubmissions`, `error_code`, `priority`, `price`; if it goes on, again after 1, 2, 4 ... minutes, then hourly. Where MLClient is off, one that is seen to run is left alone for an hour instead, unless it reports |
| its status is final | its trace | row in `trace`, `trace_set`, `trace_read_at`, and `site` of the job's last run ([its name](#the-site-of-a-job)); row in `trace_usage` ([the course](#the-course-of-cpu-memory-and-disk)); row in `trace_text` ([the text](#the-text-of-the-traces)) |
| it has its trace, is silent, and has reported again since that was asked for, or has been found DONE since | its status, then its trace, as above; looked for every 10 minutes | the row in `trace` replaced if the new one is later |
| it failed, and has its trace | its status, an hour after its last report, then after 2, 4, 8 hours more, and only when nobody who lacks a trace is waiting: anybody may start any job again. Then it reports again, and this begins anew | `status`; found DONE, see below |

- Jobs that have just ended come first, then new ones, then the backlog; the newest first.
- **Where MLClient is off, a job that was seen to run is asked about again after an hour** (`RUNNING_ASK_SECONDS`, which
  the chart sets to 3600 with `mlclient.enabled: false`). Seen to run: its status was read after its last report
  (`status_read_at` later than `last_update`), less than an hour ago, and was not final. The new collector hears only of
  changes of status, so there every running job is silent, and its end is a change: only an end that was never told waits
  for the hourly question ([decision 10](../decisions/0010-the-new-collector-writes-job-info.md)). While MLClient runs, the
  fetcher asks after 1, 2, 4 minutes and so on: MLClient reports a running job every two minutes, and a silent one may end
  at any moment without another report.
- **The database is the only work list.** It is read again every 5 seconds, so a restart or a failover
  loses nothing. A row and its flag are written together or not at all.
- No connection to CERN waits for the database: one thread writes whatever has arrived, in one statement.
  With writes of 50 ms, one connection still made 21 requests a second, and eight kept to a limit of 120
  (`tests/test_rate.py`). It keeps three database connections, and opens a fourth for as long as it
  measures how complete its work is (section 5).
- Only jobs with a report in the last 24 hours, and `last_update` is never written: whoever loads the data further
  can rely on both after a failover, as datalake-v2's nightly does. One exception: rows from before `trace_read_at`, below.
- A question without a useful answer is repeated after 10 seconds, 80 seconds, 11 minutes and an hour,
  then the job is given up; or, if it was about its status, goes on to its trace. While CERN answers nobody, tries do
  not count, and the next comes after 80 seconds, and later up to 10 minutes. A restart forgets who was given up. If one job spoils the answer about the status of 500, the others are
  asked about again at once, in parts, and that does not count either.
- `job_info.site` is the site of the job's last run, [by the name MonALISA gives it](#the-site-of-a-job); MLClient puts in
  the site of the first report.
- Rows are MLClient's to the last character, backslashes included: `tests/test_rows.py`
  compares them with what MLClient's own code writes. But for `site`, two columns of `trace` differ on purpose: MLClient leaves `requestedTTL`
  and `masterJobID` at -1, and they are read from the log here, from whole lines in CERN's words, the first of each, as any
  user can write a line into their job's log. A row from before that is only confirmed keeps -1; the job's description has
  both. Like MLClient, it sets the flag without
  a row when the database cannot take one (a job type longer than 255 characters). One difference, on
  purpose: a submit time of 0 replaces none that is there.

### A job that has run again

Anybody may start a job again under the same number. The trace read before is then of an earlier run: its run time, CPU,
memory and host. It shows by the job's reports.

- `job_info.trace_read_at` is when the question about the trace was sent that CERN last answered with one: the row in `trace`
  is as of that moment. `status_read_at` is the same for the status; an answer to an earlier question replaces none. Both are
  by this program's clock, and `last_update` by the database's: they have to agree to within 5 minutes.
- A job with `trace_read_at` before `last_update` has run again, or its last report came late. Silent again, it is asked
  about like a job without a trace, once for each time that it has reported again. A late report costs those two questions.
  These are in no hurry: they count as backlog, behind the fresh work, and not in the ages that `JobDetailsLate` watches.
  The same goes for a failed job that the hourly check finds DONE: it has run again, also if it never reported. The database
  says so: DONE, with `status_read_at` after `trace_read_at`. A job is not asked about twice at once, and of two answers
  about it the one to the later question counts.
- The new trace replaces the row, every column of it, if its last change of status is later; else the row is not touched.
  Either way `trace_read_at` moves. The JDL is not asked for again: JAliEn writes `origJdl`, which we ask for, only when a
  job is submitted; a resubmission clears `resultsJdl` and the path (`TaskQueueUtils`: `getJDL`, `resubmitJob`).
- **A later run that goes on** although the log says nothing of a resubmission shows by a last change of status after the
  final state. Read again, such a trace counts as one without an end; a first reading keeps it, as better than none.
- **If CERN has no trace to give** (any more), or no row can be made or written of it: the old row stays, `trace_read_at`
  does not move, and after five tries the job is given up, for whatever reason, and counted as `gone`. A restart asks
  again, within a day of the last report.
- **Which rows may be out of date:** `make traces-out-of-date NAMESPACE=... CONTEXT=...` prints the numbers of the jobs, one
  a line.
- **Rows from before `trace_read_at`:** where the job's last report came more than 30 minutes after the trace ended, the
  status is asked for first, and the trace once that is a final one; where CERN no longer lists the job, the trace. A
  job that has started again after that looks the same, and is asked for no trace while its status says that it runs. Of
  the last five days, as CERN keeps a trace that long, the longest silent first, and behind everything else. About 48,000
  rows in our installation on 2026-12-25. Where the job had only reported late, the row in `trace` stays. This writes rows
  of jobs older than a day: if the database fails over or is restored before the next nightly has read them, run that one
  with `INGEST_REREAD_SINCE` six days back.

### A job whose trace says no end

A job that CERN kills, as it does a whole master job at once, can simply stop being written about: its trace has no final
state. At the fifth try, the last before the job is given up, such a trace is **taken as it is** where the job has ended by
its status: CERN's answer to the last question about it, or `job_info.status` as read after the job's last report, is a
final one. Never one that runs, and not before the fifth try, which comes 72 minutes or more after the first, so that an end
that is only late has had its time.

- Its end, `finalTimestamp`, is the time of the trace's last line (none from the future). Every other column is what the
  parser gives.
- **To tell such a row:** `savingTimestamp <= 0 OR lastStatusChangeTimestamp < finalTimestamp`. No row with an end of its own
  fits: the parser gives each a time of saving, and its end is its last change of status or comes before it. A job killed
  while it ran has no time of saving (-1). One killed while saving has one, and its last change of status is before the end:
  where that change is the trace's last line, the end is set 1 ms after it.
- A trace read later that has a real end replaces the row, if its last change of status is later, as for a job that has run
  again. It is read again only if the job reports again.
- Counted in `job_details_traces_without_an_end_total`.
- **Not taken:** a later run that goes on after an earlier end and whose log does not say it was resubmitted (above): read
  again it is given up, and the row of the earlier run stays.
- A job comes this far only while the look finds it, for a day after its last report: one that had reported more than some
  22 hours before the fetcher started is not tried five times.

### The site of a job

A trace names the computing element a job ran on, `trace.site`: `ALICE::FZK::HTC`. `job_info.site` has the site, as
MonALISA names it: `FZK_HTC`. No rule gets one from the other, so the fetcher looks it up in the table `site_names`
(`trace_site`, `site`) when it writes the trace. An element that is not there gives a NULL `site`; a trace that names none
leaves `site` as it is. Rows written before 2026-12-27's release have the site of the job's first run, from MLClient.

**A new element** shows in `make verify`, which names those that the traces of the last day had and the table has not. To
give it its name, which is the one MonALISA's pages and `job_counts.site` use:

1. Add the pair to [`files/job-tables.sql`](../../charts/cern-jobs-collector/files/job-tables.sql) and release. At every
   start of the fetcher the missing pairs are inserted; none that is there is changed.
2. To have it before the next release, insert it in the database, as the owner of the tables:
   `INSERT INTO site_names (trace_site, site) VALUES ('ALICE::...', '...');`
   A pair that was wrong is corrected with an `UPDATE` of its row, which no start undoes.
3. Jobs whose trace was read meanwhile have a NULL `site` until it is filled in:
   `UPDATE job_info j SET site = n.site FROM trace t, site_names n WHERE t.job_id = j.job_id AND n.trace_site = t.site AND j.site IS NULL;`

### The course of CPU, memory and disk

The job's agent at CERN writes into the trace what the job uses, when it starts to watch the job, every 10 minutes, at
changes of state and at the end. `trace_usage` keeps that, one row a job, with a list for each quantity
([decision 11](../decisions/0011-the-course-of-cpu-memory-and-disk.md)); one line of the trace is one place in every list:

| Column | One value is |
|---|---|
| `run_seconds` | seconds of the clock since the job's last run started |
| `core_seconds` | CERN's RUNTIME: the time multiplied by the job's cores, as `trace.wallTime` |
| `cpu_percent` | `cpu_seconds` in percent of `core_seconds`: of the job's own cores, as a mean since the start. What it was between two lines is the difference of `cpu_seconds` by that of `core_seconds` |
| `cpu_seconds` | CPU time of all cores together. **Can begin far above 0,** see below |
| `memory_percent`, `rss_mb`, `virtual_mb` | memory: of the machine's; the PSS; PSS and swap PSS, not the address space. The last two in MiB, `trace.maxRSS` and `maxVirt` in bytes |
| `disk_mb` | the job's working directory |
| `rss_max_mb`, `virtual_max_mb`, `disk_max_mb` | the greatest of the three above so far, **with the peaks between two lines:** the agent measures every 30 s. NULL in rows written before these columns were there |

**The peak of memory or disk of a job is the last value of its `..._max_mb` list.** `trace.maxRSS` and `maxVirt` are the
greatest of the lines only, as MLClient writes them, and can be far below the peak: on 340 real traces of 27 December 2026
the peak of the memory was more than 10% above the greatest line in one job in four.

```sql
SELECT job_id, l.* FROM trace_usage, unnest(run_seconds, cpu_percent, rss_mb) AS l (run_seconds, cpu_percent, rss_mb) WHERE job_id = ...;
```

- **The CPU time can begin with that of an earlier job on the same machine.** Where a site gives the pilot a control group of
  its own, CERN's agent leaves the job's group behind, and a later one of the same name goes on with its counter: on 27
  December 2026 75% of the jobs at ORNL, 62% at UPB, 38% at UiB, 8% at GSI. A job's own CPU time is the last value less the
  first; `cpu_percent`, `trace.cpuTime` and `trace.aliEnCpuEfficiency` are of no use there. Such a job:
  `cpu_seconds[1] > 60 + 2 * core_seconds[1]`. For a trace without a row here nothing tells it for certain: leave CPU time and
  efficiency out for these sites. The numbers are kept as CERN gives them.
- **A trace without a row here** was written before the table was there, or has only been confirmed since.
- **Every write of a row of `trace` writes its row here,** new or replaced, in the same statement; with empty lists where the
  trace has no such line of the last run. A trace that is left alone leaves it. Nothing is deleted: whoever loads the table
  further goes by what was written.
- Only the lines of the last run count, only whole ones, and at most the last 1,100.
- **It never costs a row of `trace`.** What the database will not take with its course is written with empty lists, or if
  that fails too without a row here. Where the table is missing or may not be written, or refuses even the row with empty
  lists, every trace is written without, and the table is tried again after a minute. The log says why,
  `job_details_usage_refused_total` counts the traces written without their lines or their row, `JobDetailsCoursesRefused`
  warns, and `make verify` shows the share of the day's traces that have a row. Those courses are not made up for: the
  traces would have to be read again.
- **Switching it off:** `fetcher.usage: false`. The fetcher then does what it did before it had this and does not touch the
  table. What is there stays.
- **After a time without it** (switched off, or the table could not be written), the row of a job that ran again meanwhile
  is of its earlier run. Every write of a trace moves `trace_read_at`, so this empties all of those, and some that are
  still right. Run it **after** it is written again, with the time when that began as its end, or it takes what has been
  written since:

  ```sql
  UPDATE trace_usage u SET run_seconds = '{}', core_seconds = '{}', cpu_percent = '{}', cpu_seconds = '{}', memory_percent = '{}', rss_mb = '{}', virtual_mb = '{}', disk_mb = '{}',
    rss_max_mb = '{}', virtual_max_mb = '{}', disk_max_mb = '{}'
  FROM job_info j WHERE j.job_id = u.job_id AND j.trace_read_at > 'when it began' AND j.trace_read_at < 'when it ended'
    AND cardinality(u.run_seconds) > 0;
  ```
- **After a release from before the `..._max_mb` lists has been taken back,** a row that it replaced keeps those of the
  earlier run: they are then of another length than the rest, `cardinality(rss_max_mb) <> cardinality(run_seconds)`. Those of
  the rows it added are NULL.

### The text of the traces

CERN deletes a trace after 5 days. `trace_text` keeps its text, one row a job, masked of everything that gives access to
something and packed ([decision 13](../decisions/0013-the-text-of-the-traces.md)):

| Column | |
|---|---|
| `job_id` | as in `trace` |
| `dictionary` | the number in `trace_text_dictionary` of the dictionary that `packed` is packed with |
| `packed` | the text in UTF-8, at most 524,288 bytes, as zlib with that dictionary |
| `md5` | of the unpacked bytes |

- **What is left out** is only what `trace_usage` gives back: the lines of the course of the last run but its first one.
  Where the course is not written (switched off, or `trace_usage` has been found to refuse), the text keeps them.
- **What is masked:** CERN's access envelopes, the parts behind `authz=` and `signature=`, passwords, tokens, keys, long
  random texts, and the id in the address of a job at an ARC computing element (`.../jobs/<masked>`). The text is searched once more behind the mask; if something is found there, the line
  `text withheld: KIND` stands in its place, and `job_details_text_withheld_total{kind}` counts it. So is a text in which
  an envelope stands over several messages (`an envelope over several messages`).
- **A text above 524,288 bytes** keeps its beginning and its end, with a line between them that says how much is missing.
- **A text that cannot be made, or that the database refuses,** is the line `text not kept: could not be made`, counted in
  `job_details_text_refused_total`; the log says why. So is one for which no thread was free for 5 s
  (`job_details_texts_waiting` shows how many wait).
- **Every write of a row of `trace` writes its row here,** in the same statement, once there is a dictionary. An empty text:
  nothing was left. Nothing is deleted: the rows leave by the
  retention of whoever loads them.
- **It never costs a row of `trace`, nor a course.** What the database will not take is written as that line, or if
  that fails too without a row here. Where the table is missing or may not be written, every trace is written without, and
  the table is tried again after a minute. The log says why.
- **No dictionary, no text.** Then the log says so once, and the tables stay empty. A dictionary is made by hand:

  ```bash
  make trace-text-dictionary NAMESPACE=... CONTEXT=... DRY=1         # the same way to the end, and nothing written
  make trace-text-dictionary NAMESPACE=... CONTEXT=... CONFIRM=yes
  ```

  It runs a second program in the fetcher's container (one at a time; Ctrl-C ends it there too, so keep the command
  running), which reads the files of the traces that the fetcher reads meanwhile
  (`TEXTS=2000` of them, for `MINUTES=30` at most; nothing is asked of CERN), masks them, takes out the names of persons,
  machines and jobs, learns 32 KB of what the texts share, searches that once more for anything the mask or the search
  knows, and writes it with the next number. It prints counts only: how many texts the mask has changed and the search has
  withheld, by kind, how long each takes, the bytes a later text has and takes packed with the new one, and the accounts of
  persons and names of machines left in it. **Where an account that the texts name is left, it writes nothing**, as where the
  search finds something. The fetcher packs with the new one from within a minute. None is ever changed or removed: the rows
  name theirs.
  **It is made of real text**: it lies in its table and in the database's backups only.
- **When a new one is due:** `make verify` says so when a packed text of the last day takes a quarter more in the mean than
  when the dictionary was made. CERN's texts have changed then.
- **To read one:** `make trace-text NAMESPACE=... CONTEXT=... JOB=...` prints the text of one job. It holds names and paths.
- **Switching it off:** `fetcher.text: false`. The fetcher then does not touch the tables. What is there stays, and a job
  that runs again meanwhile keeps the text of its earlier run.

### Before it starts

The container `indexes` makes the tables where MLClient never was, and the names of the sites, adds the three lists of the
greatest to a `trace_usage` that lacks them, makes the two tables of the texts, empty (`files/job-tables.sql`; where it cannot,
it warns and goes on), and then adds its columns to `job_info`, lets
`job_info.site` be NULL and makes its indexes (`files/job-details-indexes.sql`). `ALTER TABLE` takes the whole table, and
everybody queues behind it while it waits, so it waits 2 seconds, at most five times, 10 seconds apart. Held for good, the container fails and says who holds the table
(`kubectl logs ... -c indexes`), and Kubernetes starts it again, after a growing pause. When all that is there, no lock is
taken. **The image needs the chart of the same release:** without the columns the fetcher writes nothing.

## 2. The limits

In the chart's values, for all connections together. Opening a connection counts as a request. 0 in any of them: it asks
nothing.

| Setting | At most | |
|---|---|---|
| `fetcher.maxRequestsPerSecond` | 200 | in a second |
| `fetcher.meanRequestsPerSecond` | 120 | on average over a day. Unset: 120, or the most in a second if that is less |
| `fetcher.maxConnections` | 8 | at CERN's 48 ms they reach some 165 requests a second |

CERN has been told of 120 requests a second and 8 connections. We read the 120 as a mean over a day
([decision 8](../decisions/0008-the-limit-is-a-mean.md)).

- A request is sent while holding a lock, and the next one waits its turn, so there are no bursts.
- **What goes out above the mean comes from an allowance**, where the most in a second is above the mean. It begins full,
  what is not asked fills it again, and in any 24 hours no more leave than the mean allows. It holds six hours of the
  difference, at most four hours of the mean; with 200 and 120 that is 1,728,000 requests, filled with 100 a second.
  **When it is empty, what fills it is the speed**: 100, and no longer 120. A full one lasts 5 to 7 hours of the fastest
  peak; from empty it takes 4.8 hours without a request to fill.
- What is left is written into `/run/fetcher/allowance` once a minute, less the most that can go out until the next time.
  So a crash gives nothing back, and costs up to a minute of the most (12,000 requests at 200). Time is counted from the
  start of the machine (`/proc/uptime`), which nobody sets and which goes on while the machine is suspended.
  **Only no file at all means full.** A file that cannot be read, is broken or is from later than now means that nothing
  is saved up.
- While it cannot be written, nothing is asked, and `/healthz` fails after ten minutes: the kubelet starts the container
  again, which empties the directory but for this file.
- **A new pod begins with a full allowance**: a release, a change of values, `make fetcher-restart`, a drained node, and a
  restart of the node, because the directory is in memory. Each can add up to a whole allowance to that day. So do not
  replace the pod over and over.
- It starts at a quarter of what the two limits leave: the most in a second, or what fills the allowance while that is
  empty. It halves its speed when answers take three times as long as usual or more than 1% fail, down to 1/64 of what the
  limits leave, and goes back up by half every 30 seconds. It halves what it really asks: with the allowance empty, half
  of what fills it.
- An answer has a minute, a new connection 20 seconds, 3 of them to reach the server; until it has, nobody else asks.
  Then it hangs up.
- After a connection that failed, or never brought an answer, the next is opened after 1, 2, 4 ... seconds, up
  to 5 minutes, one at a time.
- **Two fetchers never ask at the same time**, also when the database fails over or vanishes. The one at work
  has a lock in the database, asks every 2 seconds whether it still has it, and 15 seconds after the last yes
  it stops and hangs up, by its own clock. What it has not written by then it drops. Whoever gets the lock waits
  20 seconds first. So nothing is asked for 20 seconds after every start and every failover. (A program that is
  frozen cannot hang up: its connections stay open, silent, until it wakes up.)
- What the lease does not cover is two primaries at once, each with a lock to give. A database that fails over by itself can have
  two for a short time: with CloudNativePG 1.30 up to about 35 seconds (section 9). A second fetcher does not exist then: there is
  one replica with `Recreate`, and Kubernetes replaces the pod of a node it cannot reach after 300 seconds. This is from documentation
  and settings; nobody has cut off a primary to see it. **So never run two replicas, and after losing a node do not delete the
  fetcher's pod by force in the first three minutes.**
- More than 200 requests a second, a mean above 120 or more than 8 connections are refused twice: by
  `values.schema.json` and by the program. So is a mean above 0 and below 1 (by the program only where the most in a
  second is above it). A mean above the most in a second does not render (the program itself would only save nothing up).
  Limits above 0 while MLClient's own loops are on do not render.

## 3. Stop it

**At once**, for example because CERN asks:

```bash
make fetcher-stop NAMESPACE=... CONTEXT=... CONFIRM=yes
make fetcher-go   NAMESPACE=... CONTEXT=... CONFIRM=yes
```

No request leaves after that; answers under way are still written. It is a file in the pod, `/run/fetcher/stop`. That
survives a restart of the container, **not a new pod**, so also change the values: back to MLClient's loops, see
below; or, if CERN wants nobody to ask, both limits to 0 with `fetcher.nobodyAsks: true`, without which that
does not render. After a day without anybody asking, job details are lost.

**The way back to MLClient's loops**, at any time, in one change:

```yaml
mlclient: {detailLoops: true}
fetcher: {maxRequestsPerSecond: 0, maxConnections: 0}
```

MLClient restarts and its loops begin after 5 to 15 minutes. There is nothing to convert. Later set
`fetcher.enabled: false`. The three indexes stay. With MLClient's loops more than half of all jobs stand
in them until the retention deletes them, and every flag that is set changes an index: if it is for long, remove them:
`DROP INDEX CONCURRENTLY job_info_no_jdl_idx;`, and the same for `job_info_no_trace_idx` and `job_info_not_done_idx`.

## 4. Going up

| Step | `maxRequestsPerSecond` and `maxConnections` | Go on when |
|---|---|---|
| 1. Look only. Asks CERN nothing | 0 and 0, `mlclient.detailLoops: true` | its log says `at most 0 requests a second`; `job_details_jobs_waiting` and `job_details_jobs_later` together agree with the database |
| 2. In place of MLClient's loops, with no more than they ask | 15 and 1, the chart's default; `mlclient.detailLoops: false` | answers as fast as on the first day, under 1% failed; `make verify` finds `status` and submit time above 95%, and no submit time that cannot be |
| 3 | 25 and 2 | the same, and `job_details_allowed_requests_per_second` stays at the limit |
| 4 | 50 and 4 | the same; the backlog of the last day shrinks; `make verify` is content |
| 5 | 120 and 8, the most on average | the same for some days |
| 6. Peaks | 150 and 8; `meanRequestsPerSecond` stays unset, so 120 | for some days, also in the busiest hours: answers as fast, under 1% failed, and `job_details_allowance_requests` comes back up every day |
| 7 | 200 and 8, the most the program allows | |

**If answers get slower or fail with a higher limit, go back one step**, also when the brake has already slowed down by
itself: then CERN has shown what it can take.

**Back from the peaks:** `fetcher.maxRequestsPerSecond: 120`, or less, and no `meanRequestsPerSecond` above it. Then there is
no allowance, and it behaves as before there was one. To lower only the mean, set `fetcher.meanRequestsPerSecond`. Either is
a change of values, so a new pod: with a lower mean and peaks left on, that pod begins with a full allowance.

A job needs two requests, so 120 a second without peaks is enough for 57 new jobs a second, and 15 for 7. When more come,
traces go first and JDLs fall behind, the backlog grows, and `JobDetailsLate` fires.

Step 2 restarts MLClient. Its log then says `the collector's own three loops are switched off`. How: each loop has a thread of its
own, and `CollectorWithoutLoops` gives that thread a task that never ends before it starts MLClient. **It still opens one
connection to JAliEn when it starts**, and asks for one directory; it hangs up after a minute. That one is not among the
fetcher's connections.

## 5. Is it working?

```bash
make verify NAMESPACE=... CONTEXT=...     # are the jobs complete? asks the database
make status NAMESPACE=... CONTEXT=...     # pods, newest rows, what waits, how fast it may ask
make logs PART=fetcher NAMESPACE=... CONTEXT=...
make metrics PART=fetcher NAMESPACE=... CONTEXT=...
```

**What the log can hold:** numbers of jobs, and an error by its sort and its place in the program, never with its message, which
can quote a piece of a trace or of a JDL. So it may be kept where more people read than those who may read the tables. Only what
concerns a connection is said in full.

Ask the database, not the program: `make verify`. Of the jobs that fell silent in the last hour, nearly all should have everything.
**Silent is not ended**: jobs can go on running for more than an hour after their last report (2026-12-23: a fifth of the silent
ones, most of them of one batch). They have no trace, and only the last line, about those that ended, says whether traces are
late. With the new collector in MLClient's place every running job is silent, so that the share that still runs is large. The query: [`scripts/sql/complete.sql`](../../scripts/sql/complete.sql).

It also says which share of the DONE jobs of the last day have a trace that ended more than an hour before their last report
([`earlier-run.sql`](../../scripts/sql/earlier-run.sql)): traces of an earlier run, and reports that came very late. It does not
fail on it.

And it counts the jobs that have dropped out without an end: their last report is 1 to 2 days old, they have no trace
and no final status, and nobody asks about them any more ([`without-end.sql`](../../scripts/sql/without-end.sql)). It does
not fail on it. One with a final status gets its row at the fifth try, whatever its trace says of its end
([above](#a-job-whose-trace-says-no-end)).

And it says which share of the traces read in the last day have their course in `trace_usage`
([`usage.sql`](../../scripts/sql/usage.sql)). It does not fail on it.

And which share of the traces read in the last day have their text in `trace_text`, how many bytes a packed one takes, and
whether a new dictionary is due ([`text.sql`](../../scripts/sql/text.sql)). It does not fail on it.

And which share of the jobs of the last day that ended have each of [what CERN's queue says of a job](../decisions/0012-what-cerns-queue-says-of-a-job.md):
resubmissions, an error code, a priority, a price ([`queue-values.sql`](../../scripts/sql/queue-values.sql)). A share of 0,
other than of resubmissions, says that CERN does not fill it. It does not fail on it.

It also looks whether `GetPS` gives submit times in the same unit as the `GetJob` of MLClient's loops did: a job cannot be submitted
after it was started, nor months before ([`submitted.sql`](../../scripts/sql/submitted.sql)).

| Metric (`job_details_...`) | |
|---|---|
| `requests_total{kind, result}` | `ok`; `in_vain`: an answer without what was asked for; `failed` |
| `answer_seconds` | how long CERN takes, by kind |
| `jobs_waiting{kind, backlog}` | jobs that lack something and whose turn has come. If it grows, the limit is too low |
| `jobs_later{kind, backlog}` | jobs that lack something and are not due yet: the last answer was of no use, or a job run again still runs. Running jobs of the new collector's are not counted: the program has forgotten them until their hour is over. No sign of trouble |
| `jobs_given_up{kind}` | not asked about any more, until the next restart. Some 100 always: a machine at CERN reports made-up jobs with the numbers 3456789000 to 3456789099 |
| `oldest_unasked_seconds{kind, backlog}` | the longest any job has waited for its first question: about its JDL since it was first seen, about its status since its last report, about its trace since CERN has said that it has ended |
| `limit_requests_per_second`, `mean_limit_requests_per_second` | the limits: the most in a second, and on average over a day |
| `allowed_requests_per_second` | what the brake allows now, an empty allowance included |
| `ceiling_requests_per_second` | what the two limits leave, however well CERN answers: the most in a second, or what fills the allowance while that is used up |
| `allowance_requests` | what may still go out above the mean; `NaN` where the most in a second is not above the mean |
| `allowance_unwritable` | 1 while what is left cannot be written down, and so nothing is asked |
| `answers_unwritten` | at 500 the database is too slow or away, and the questions wait for it |
| `status_jobs_total{listed}` | whether CERN's answers name the jobs we ask about |
| `status_values_total{column}` | of those listed, how many came with `resubmissions`, `error_code`, `priority` or `price` set: other than 0, and an error code other than none |
| `traces_read_again_total{result}` | jobs that had a trace and were asked about once more. `replaced`: the row is now of a later run. `the_same`: the answer was not later than the row: the report was only late, or we asked before CERN's log had the new run. `gone`: nothing that could take the row's place, the old one stays |
| `traces_replaced_total` | rows in `trace` replaced by a later run's |
| `traces_without_an_end_total` | rows written of jobs whose trace says no end ([above](#a-job-whose-trace-says-no-end)): killed ones, some thousands where CERN kills a master job |
| `usage_rows_total`, `usage_lines_total` | rows written into `trace_usage`, and the lines of CPU, memory and disk in them |
| `usage_without_lines_total` | traces read that have no such line of the job's last run |
| `usage_refused_total` | traces written without their course, which the database would not take. 0 on a good day; the log says why |
| `text_rows_total`, `text_plain_bytes_total`, `text_packed_bytes_total` | rows written into `trace_text`, and the bytes of their texts, plain and packed |
| `text_masked_total` | those whose text the mask has changed |
| `text_withheld_total{kind}` | those in which a line says that the text is withheld, by what the search has found |
| `text_refused_total` | traces written without their text, or with the line that it is not kept. 0 on a good day; the log says why |
| `texts_waiting` | traces that wait for a thread to make their text: at 4 whoever asks CERN waits for a place, 5 s at most |
| `text_dictionary`, `text_dictionary_packed_bytes`, `text_mean_packed_bytes` | the dictionary in use (0: none), the bytes a text took packed with it when it was made, and take now, of the last 1,000 |
| `connections`, `looks_failed_total`, `last_look_timestamp_seconds` | |
| `recent_jobs` | the jobs whose last report is 7 to 60 minutes old: those that `make verify` looks at |
| `recent_share{what}` | the share of these, 0 to 1, that has its JDL (`jdl`), a status (`status`), a submit time (`submitted`) and, of those that have ended (they have their trace, or a status that says so; a `ZOMBIE` has not, CERN has only lost touch with it), their trace (`trace_of_ended`). A job without a status or a submit time counts as lacking it. NaN when there is no such job |
| `recent_timestamp_seconds` | when the two above were last measured; 0: not yet, and they are NaN. The fetcher that holds the lease measures every 10 minutes. It reads the whole table, for 30 s at most. A measurement that fails counts in `looks_failed_total` and leaves the old values |
| `heap_used_bytes`, `heap_max_bytes`, `gc_seconds_total`, `start_timestamp_seconds` | the Java machine |
| `path_spans_total`, `path_spans_exported_total{result}` | only with [paths](#paths) on: spans that are to be sent, and those the receiver took (`sent`) or did not (`failed`). What is in neither for long has been dropped by a full queue |

| Alert | Means |
|---|---|
| `JobDetailsLate` | jobs wait for more than 20 minutes for a first question that is due: more arrive or end than the limit allows; twice the number of new jobs a second is needed. Jobs that still run do not count |
| `JobDetailsAllowanceSpent` | for two hours more than 1,000 jobs have waited with the allowance used up (`ceiling_requests_per_second` below the limit): we cannot keep up within what is allowed. After an outage it goes away by itself; else the need is above what fills the allowance |
| `JobDetailsLooksFail` | the fetcher cannot read the database, or not one of its three queries, and does not see new jobs. Its log names the query. A measurement of completeness that fails is counted here, too |
| `JobDetailsSlowedDown` | half an hour at less than half of `ceiling_requests_per_second`, while jobs wait: CERN is slow or failing, or somebody has stopped it, or the database is away, or the allowance cannot be written. An empty allowance alone does not fire it, nor a quiet hour after a slow one |
| `JobDetailsWithoutStatus` | CERN's lists lack more than a sixth of our jobs. If nearly all: `GetPS` does not work for us, go back to MLClient's loops |
| `JobDetailsStatusFails` | most questions about the status (`GetPS`) fail. Jobs get JDL and trace, but no status, and nothing else shows it. The log says why; if our library cannot read the answers any more, go back |
| `JobDetailsGivenUp` | CERN answers, but without what was asked for, for more than 5% of the jobs |
| `JobDetailsCoursesRefused` | in the last hour traces were written without the lines of their course, or without a row in `trace_usage`: the database would not take them. The log says why |
| `JobDetailsIncomplete` | for half an hour, more than 5 in 100 of the jobs of the last hour have lacked a detail; the label `what` says which. A job is asked about for a day after its last report, then the detail is lost |
| `JobDetailsNotMeasured` | how complete the work is has not been measured for an hour: the fetcher's log says why |

### Paths

A path (a trace of OpenTelemetry; a job's `trace` is CERN's text) says for one question to CERN where its time went and why
it failed ([decision 14](../decisions/0014-paths-by-opentelemetry.md) has the spans). Off until the chart has an endpoint,
for OTLP over HTTP:

```yaml
fetcher:
  otel:
    OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector.monitoring.svc.cluster.local:4318
    # by default a share of 0.02 is chosen at the start; where the receiver chooses which to keep, parentbased_always_on
```

Every variable of OpenTelemetry may go there; the fetcher says once that paths are on, then when the receiver stops or starts
taking them, and once if it has to turn them off (`paths are off`: a full memory, a dead thread or a fault in the libraries;
only a restart turns them on again, and nothing else is affected).

- **Find one job:** its number is `alice.job.id`, or in `alice.job.ids` for a question about several; `status = error` finds
  what failed or was found to be late, with its sort in `error.type` (`given_up`, `late`, `lease_ended`, `refused`,
  `text_withheld`, `text_not_kept`, `course_refused`, or the class of an exception). With a head sampler most paths of an
  ordinary job do not exist.
- **The log:** a line about a job ends with `trace_id=` and `span_id=` where its path is recorded.
- **No contents:** what a span may say is the list `Spans.Key`. A new entry is a decision, not a convenience: the repository
  is public and paths are read by more people than the rows.
- **Never at the cost of the collection:** a receiver that is away, refuses, is slow or hangs up costs spans only
  (`tests/test_paths.py`). At the end the queue is sent for a quarter of a second at most; in the pod Java gets no signal to
  end (it is started from a shell), so the spans of the last seconds are lost there.
- **What it costs** ([measured](../decisions/0014-paths-by-opentelemetry.md#what-it-costs)): all paths are 1.4 kB a question as
  sent and some 30 to 40 MB of memory; what they cost the processor was less than two runs differ by. At 20 questions a second
  all of them are some 2.5 GB a day.

## 6. When something breaks

| | What happens |
|---|---|
| connections break, answers fail or are slow | slower at once, then back by itself; the jobs concerned are asked about again |
| CERN is away | one attempt every 5 minutes at most; afterwards the newest jobs first |
| the receiver of paths is away, refuses or is slow | spans are lost, nothing else; the log says it once, `path_spans_exported_total{result="failed"}` counts |
| the program or its node dies | the next one starts with what the database says is missing. In the same pod it has no more of the allowance than the one before; a new pod has a full one |
| the allowance cannot be written (the directory, which the traces share, is full) | nothing is asked until it can be; the log and `make status` say so; after ten minutes the kubelet starts the container again, which empties the directory but for the allowance |
| the database fails over | no requests until 20 seconds after it is back; answers not yet written are dropped and asked for again, like what the new primary has lost |
| one of its threads hangs | after ten minutes the kubelet restarts it (`/healthz`). Not because CERN or the database is away |
| one of its looks at the database fails | the others go on; the log and `looks_failed_total` say so |
| the Grid certificate expires | no new connections, and it does not start again: [mlclient.md](mlclient.md), section 4 |
| an answer nobody can read, or too large for the memory | it costs that job five questions, and no other job its details |
| the memory is full for three answers in a row, or the image's classes are not the ones ours were built with | the program ends, and the kubelet starts it again: look for the reason in the log of the previous container |

## 7. Known limits

- **An end that nothing tells, of a job whose last report is more than a day old, is not found**: the fetcher asks about a
  job for a day after its last report. With the new collector, whose reports are changes of status, that is a job that had
  run for longer. `make verify` counts them.
- **A second run that is never reported is noticed only if a failed job ends DONE in it** (the hourly check). Else the
  fetcher goes by `last_update`, which the collector writes when it hears of a job: MLClient only of jobs that report their
  CPU use, and of those that ran under a minute only 58% (2026-12-25).
- **A job that its agent at CERN puts back to WAITING** (`JobAgent`: it could not start it, or had to end it) has both runs in
  one log without the line that says it was resubmitted, at which the parser begins anew. `wallTime`, `maxRSS` and `maxVirt` are
  then the greater of both runs, and `cpuTime` can count both. As with MLClient.
- **After a resubmission the image's `Trace` keeps the last CPU reading of the earlier run.** Where that was small (no more than
  a minute above the new run's first), `cpuTime` of the last run is short by it, and `cpuEfficiency` with it.
- Traces above 64 MB are given up.
- What the lease cannot see: a virtual machine that is suspended from outside loses its sense of time. Its
  fetcher could go on for up to 15 seconds after it wakes up, until it notices that its lock is gone.
- Two primaries at once (section 2): from documentation and settings, never tried.
- **Seen, not explained: at some hours the collector's last report of a job comes long after the job's end.** The median, by
  the hour of the last report, in UTC: 16 to 17 minutes at 07 and 08 on 2026-12-23, 15 at 19 and 12 at 16 on 2026-12-22, 12 at
  19 and 9 at 18 on 2026-12-23; 0 at 10 to 13 and at 16 on 2026-12-23. The jobs' details come later by as much. It belongs to
  MonALISA or MLClient, not to this program.

## 8. Changing it

`make build test test-troubles test-acceptance` runs all of the fetcher's tests, in a network namespace without a way out, with the image's own
Java and library, a stub of CERN's server and a real PostgreSQL. **Never point it at a CERN host.** The
acceptance test (`test_acceptance.py`, about six minutes, once as MLClient reports and once as the new collector does) plays 40 new jobs a second through slow answers,
errors, broken connections, a restart and a failover, with writes that take 50 ms and all waiting times six times
shorter. `test_two_fetchers.py` runs two at once through failovers, `test_backlog.py` measures the rate and the memory
with a million jobs waiting, and after a day without CERN at five times the load of 2026-12-23. A merged change
runs nowhere until an image has been released and a deployment names its digest.

After the first push of a new package, `make image-public VERSION=...` has to say that anybody can fetch it: new packages on GitHub's
registry are private.

## 9. In datalake-v2

Our installation. It runs from this chart; its settings are in [datalake-v2](https://github.com/agh-alice/datalake-v2),
`envs/prod/orchestration/values.yaml`, `cern-jobs-collector.fetcher` and `cern-jobs-collector.mlclient.detailLoops`. The switch has a
twin in `envs/prod/storage/values.yaml`, `fetcher.enabled`, which lets the pod into the database: switch both in the same change.
Argo CD puts back what is changed by hand.

```bash
make verify NAMESPACE=datalake-orchestration CONTEXT=...
```

### The stages of 23 December 2026

**Stage 5 is live since 2026-12-23 15:39 UTC.** Every stage was a commit, and the way back is to revert it.

| Stage | Values | Go on when |
|---|---|---|
| 1. Look only. Asks CERN nothing | `images.fetcher` = the digest from the workflow `collector-image`; `fetcher.enabled: true` in **both** charts (storage lets it into the database); limits 0; MLClient's loops stay on. Before that, check that the image can be pulled without a login | its log says `at most 0 requests a second`; `job_details_jobs_waiting` and `job_details_jobs_later` together agree with the database; `LandingWritesStalled` is quiet |
| 2. In place of MLClient's loops, with no more than they ask | `mlclient.detailLoops: false`, 15 requests a second, 1 connection | answers as fast as on the first day (below), under 1% failed; of the first query of `make verify` `status` and `submitted` above 95, and the second one finds no difference |
| 3 | 25 and 2 | the same, and `job_details_allowed_requests_per_second` stays at the limit |
| 4 | 50 and 4 | the same; the backlog of the last day shrinks; of the first query of `make verify` `jdl`, `status`, `submitted` and `trace_of_ended` above 95 |
| 5 | 120 and 8, the most the program allowed then | the retention fits `landing`: at 40 jobs a second with all details, 14 days do not (`docs/capacity/`) |

What was measured on 2026-12-23. The owner decided to go up without waiting for CERN's answer, and without a day at every
stage; stage 3 was left out.

| Stage, UTC | Questions a second | An answer took, on average | Failed |
|---|---|---|---|
| 2, 14:03 to 14:37 | 12.5 | 45 ms | 0 of 19,096 |
| 4, 14:37 to 15:39 | 42.2 | 48 ms | 4 of 152,233 |
| 5, from 15:39 | 100.6 | 48 ms | 9 of 360,813 in the first hour |
| 5, from 17:02, without the pauses of the program (#50) | 114.3 while there was a backlog, the most that 120 allows with its margin | 47 ms | 17 of 851,001 in three hours |

- `GetPS`: 1,939 questions about 961,481 jobs, none failed, every job named; 0.19 s on average, for up to 500 jobs. No
  implausible submit time.
- A trace is complete when the status is final: 0.2% of 419,000 had no end yet when they were asked for.
- Of the jobs silent for 7 to 60 minutes at 19:56, 100% had their JDL, and of those that had ended 99.98% their trace.

About 10 new jobs a second came on average on 2026-12-23. Stage 2 restarted MLClient with another image: `images.mlclient` plus our
classes. Whether anybody can fetch an image of datalake-v2: `make image-public REPOSITORY=ghcr.io/agh-alice/datalake-v2-collector
VERSION=<commit>`.

There, `hack/tests/test_job_details_fetcher.py` pins the stage (`Off.test_production_is_at_stage_5`): change that one test in the same
commit.

### Two alerts that watch from the database

They are in the storage chart, and see also what the fetcher cannot say itself.

| Alert | Means |
|---|---|
| `LandingFetchesStalled` | no rows arrive, whoever should fetch them |
| `LandingWritesStalled`, only while MLClient runs | MLClient writes no reports: it hangs. With the fetcher on it counts, among the newest 100,000 jobs, those whose `last_update`, which only MLClient writes, is less than a minute old. The probe that restarts MLClient goes by the same. If the database gives no answer for ten minutes, the probe restarts MLClient once, and again every quarter of an hour. If MLClient is well all the same, look whether the metric `cnpg_landing_collector_jobs_heard_of` is there: it needs `GRANT SELECT ON job_info TO pg_monitor`, which the fetcher's init container gives at every start |

### Two primaries at once

What section 2 says comes from here. When the primary of `landing` is cut
off, CloudNativePG 1.30 lets a replica take over once it has seen the primary's Lease unchanged for 15 seconds
(`docs/src/failover.md`). It shuts down a primary that reaches neither the Kubernetes API nor any other instance
(`docs/src/instance_manager.md`), by the liveness probe: every 10 seconds, three failures, then
`smartShutdownTimeout: 15`. So for up to about 35 seconds there can be two. A second fetcher does not exist
then: there is one replica with `Recreate`, and Kubernetes replaces the pod of a node it cannot reach after 300 seconds. On
the live cluster, 2026-12-23: `.spec.probes.liveness.isolationCheck.enabled` is `true`, the Lease `landing` has
`leaseDurationSeconds: 15`, the pods of this namespace tolerate `unreachable` for 300 seconds. This is from documentation and
settings; nobody has cut off a primary to see it. **So never run two replicas, and after losing a node do not
delete the fetcher's pod by force in the first three minutes.**
